package com.lavasec.app.foundation.recovery

import java.util.UUID

/** What the running tunnel reports about itself. Times are wall-clock epoch milliseconds. */
data class RecoveryEvidence(
    val health: ResolverHealth,
    val lifecycleIsActive: Boolean = true,
    /** Null once setup is complete. */
    val startupPhase: StartupPhase? = null,
    val pauseEndsAt: Long? = null,
    val isChained: Boolean = false,
    /** Null when the chained driver has not reported, which reads as normal. */
    val runtimeCondition: RuntimeCondition? = null,
    /** The tunnel that is live now. Null when the runtime cannot say. */
    val tunnel: TunnelIdentity? = null,
)

/**
 * Facts gathered for one decision. Every default withholds authority, so a fact that the runtime
 * cannot establish never permits a restart. `contracts/recovery/facts.json` defines each field.
 */
data class RecoveryInputs(
    val dns: DnsServiceState,
    val pathSatisfied: Boolean = true,
    val confirmedDevice: ResolverTier? = null,
    val deviceCaptureOnCurrentRoute: Boolean = false,
    val tunnelOnly: Boolean = false,
    val hasDeviceTier: Boolean = false,
    val repairPermitted: Boolean = false,
    val relaunchGuaranteed: Boolean = false,
    val attempts: List<Long> = emptyList(),
    val lastCommitted: Long? = null,
    val transition: RecoveryTransition? = null,
)

/** The whole answer: one step, who owns it, and what to show meanwhile. */
data class RecoveryDecision(
    /** The incident, shared by presentation and by the authorization of a command. */
    val scope: UUID,
    val step: RecoveryStep,
    val service: DnsServiceEvidence,
    val severity: ConnectivitySeverity,
    val budget: RestartBudget? = null,
) {
    /** Only a repair that the user owns offers Reconnect. */
    val primaryAction: RecoveryAction
        get() = if (step.owner == RecoveryOwner.USER) RecoveryAction.RECONNECT else RecoveryAction.TURN_OFF
}

/**
 * The one recovery decision, equal to iOS `ConnectivityHealthSupervisor.decide`. Both run the cases
 * in `contracts/recovery/scenarios/decide`. To change a decision, change the contract in
 * lavasec-infra first. Never add a rule for one platform here: a platform differs in how it gathers
 * facts and performs steps, and declares that in its capability profile.
 *
 * Nothing in the running tunnel calls this yet. Wave R4 of lavasec-infra
 * plans/2026-12-27-cross-platform-recovery-ui-and-qa-feedback-scaffold-plan.md does.
 */
object RecoveryTree {
    private const val SECOND = 1_000L

    /** A wall clock that stepped back ends the wait instead of extending it. */
    internal fun probationHasExpired(since: Long, nowMillis: Long): Boolean {
        val age = nowMillis - since
        return age < 0 || age >= RecoveryBounds.ANSWER_PROBATION_SECONDS * SECOND
    }

    /**
     * Milliseconds left before a confirmed silent Device tier may restart, or null when nothing holds
     * it. Another tier's answer that is only in doubt may still be serving. A chained session also
     * holds the restart from the first unserved lookup, so its own check answers first.
     */
    fun deviceRecaptureHoldRemaining(dns: DnsServiceState, isChained: Boolean, nowMillis: Long): Long? {
        val unserved = dns.unservedSince ?: return null
        fun remaining(since: Long, seconds: Int): Long? {
            val age = nowMillis - since
            return (seconds * SECOND - age).takeIf { age >= 0 && it > 0 }
        }
        return listOfNotNull(
            dns.unprovenSince?.let { remaining(it, RecoveryBounds.ANSWER_PROBATION_SECONDS) },
            if (isChained) remaining(unserved, RecoveryBounds.CHAINED_DEVICE_RECAPTURE_GRACE_SECONDS) else null,
        ).maxOrNull()
    }

    fun decide(evidence: RecoveryEvidence, inputs: RecoveryInputs, nowMillis: Long): RecoveryDecision {
        val health = evidence.health
        // Judge the stored answer, before time is applied: past its bound a doubt names no tunnel, and
        // would restart for the old tunnel before the new one had its check.
        val liveTunnel = evidence.tunnel.takeIf { evidence.lifecycleIsActive && evidence.isChained }
        val staleTunnel = inputs.dns.evidence.isTunnelAnswer &&
            (liveTunnel == null || inputs.dns.answeredOver != liveTunnel)
        val dns = inputs.dns.current(nowMillis)
        val service = if (staleTunnel) DnsServiceEvidence.Checking else dns.evidence
        fun result(step: RecoveryStep, severity: ConnectivitySeverity, budget: RestartBudget? = null) =
            RecoveryDecision(dns.scope, step, service, severity, budget)
        fun recovering(step: RecoveryStep) = result(step, ConnectivitySeverity.RECOVERING)

        if (!evidence.lifecycleIsActive) return recovering(RecoveryStep.None)
        val condition = evidence.runtimeCondition ?: RuntimeCondition.NORMAL
        val surrendered = inputs.transition == RecoveryTransition.SURRENDER && evidence.isChained &&
            condition == RuntimeCondition.RETIRED
        val paused = evidence.pauseEndsAt != null && evidence.pauseEndsAt > nowMillis
        if (!surrendered && (condition == RuntimeCondition.RETIRED || paused)) return recovering(RecoveryStep.None)
        if (!inputs.pathSatisfied || !health.pathSatisfied || condition == RuntimeCondition.OFFLINE) {
            return result(RecoveryStep.WaitForPath, ConnectivitySeverity.NETWORK_UNAVAILABLE)
        }
        if (surrendered) return recovering(RecoveryStep.ChangeMode(RecoveryTransition.SURRENDER))
        if (evidence.startupPhase != null) {
            return if (evidence.startupPhase == StartupPhase.BLOCKED_DNS_ROUTES) {
                result(RecoveryStep.Reconnect, ConnectivitySeverity.NEEDS_RECONNECT)
            } else {
                recovering(RecoveryStep.CheckDNS)
            }
        }
        val transition = inputs.transition
        if (transition != null && transition != RecoveryTransition.SURRENDER &&
            inputs.repairPermitted && inputs.relaunchGuaranteed
        ) {
            return recovering(RecoveryStep.ChangeMode(transition))
        }
        // The driver owns its session's repair. A peer reply can also wake an idle session, so only the
        // driver may confirm one.
        if (evidence.isChained && condition == RuntimeCondition.REVALIDATING) return recovering(RecoveryStep.VerifyTunnelDNS)
        if (evidence.isChained && condition != RuntimeCondition.NORMAL) return recovering(RecoveryStep.VerifyTunnel)

        // Failures of the physical resolver never diagnose a chained session.
        val raw = if (evidence.isChained) ConnectivitySeverity.HEALTHY else ResolverSeverity.assess(health, nowMillis)
        val check = if (evidence.isChained) RecoveryStep.VerifyTunnelDNS else RecoveryStep.CheckDNS
        val tunnelCheck = if (inputs.tunnelOnly) RecoveryStep.CheckTunnelDNS else RecoveryStep.VerifyTunnelDNS
        val device = when (service) {
            DnsServiceEvidence.Checking -> return recovering(check)
            is DnsServiceEvidence.Served -> return serving(service.tier, service.kind, raw, dns, check, ::result)
            is DnsServiceEvidence.Verified -> return serving(service.tier, service.kind, raw, dns, check, ::result)
            is DnsServiceEvidence.Uncovered -> service.tier
        }

        val reason = when {
            device != null && device == inputs.confirmedDevice && !inputs.deviceCaptureOnCurrentRoute -> {
                if (deviceRecaptureHoldRemaining(dns, evidence.isChained, nowMillis) != null) return recovering(tunnelCheck)
                RestartReason.DEVICE_DNS_RECAPTURE
            }
            evidence.isChained -> return recovering(tunnelCheck)
            // Silence or a refusal cannot establish a local fault. A receive fault can.
            !inputs.hasDeviceTier && raw == ConnectivitySeverity.NEEDS_RECONNECT &&
                health.lastFailureReason == ResolverSeverity.RECEIVE_FAILED -> RestartReason.WEDGE
            device == null && (raw == ConnectivitySeverity.NEEDS_RECONNECT ||
                health.lastFailureReason == ResolverSeverity.HTTP_STATUS) -> return recovering(RecoveryStep.WaitForUpstream)
            else -> return recovering(RecoveryStep.CheckDNS)
        }

        if (!inputs.repairPermitted) return recovering(RecoveryStep.CheckDNS)
        val budget = RestartBudget.of(reason, inputs.attempts, inputs.lastCommitted, nowMillis)
        return when {
            // A spent budget outranks a cooldown that is still running.
            !inputs.relaunchGuaranteed || budget.remaining == 0 ->
                result(RecoveryStep.Reconnect, ConnectivitySeverity.NEEDS_RECONNECT, budget)
            budget.retryAt != null -> result(RecoveryStep.Cooldown, ConnectivitySeverity.RECOVERING, budget)
            else -> result(RecoveryStep.Restart(reason), ConnectivitySeverity.RECOVERING, budget)
        }
    }

    /** Service that works, even unproven, keeps its status. A doubt only orders a check. */
    private fun serving(
        tier: ResolverTier,
        kind: ResolverKind,
        raw: ConnectivitySeverity,
        dns: DnsServiceState,
        check: RecoveryStep,
        result: (RecoveryStep, ConnectivitySeverity, RestartBudget?) -> RecoveryDecision,
    ): RecoveryDecision {
        val severity = when {
            tier == ResolverTier.TIER_TWO && kind == ResolverKind.DEVICE -> ConnectivitySeverity.USING_DEVICE_DNS_FALLBACK
            tier == ResolverTier.TIER_TWO -> ConnectivitySeverity.USING_ENCRYPTED_FALLBACK
            raw == ConnectivitySeverity.DNS_SLOW -> ConnectivitySeverity.DNS_SLOW
            else -> ConnectivitySeverity.HEALTHY
        }
        return result(if (dns.unprovenSince == null) RecoveryStep.None else check, severity, null)
    }
}

package com.lavasec.app.foundation.recovery

import com.lavasec.app.foundation.parity.JsonFields
import com.lavasec.app.foundation.parity.SharedContracts
import kotlin.math.roundToLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared recovery contract, run against [RecoveryTree]. iOS runs the same files against its
 * shipping tree, so the two decisions cannot differ in any listed case.
 */
class RecoveryContractTest {
    @Test
    fun `every scenario is decided as the contract says`() {
        val scenarios = SharedContracts.readAll("recovery/scenarios/decide").flatMap { it.list("scenarios") }
        assertTrue("only ${scenarios.size} scenarios", scenarios.size > 100)
        val ids = mutableSetOf<String>()
        for (scenario in scenarios) {
            val case = decide(scenario)
            assertTrue("${case.id} is listed twice", ids.add(case.id))
            assertEquals("${case.id}: ${case.why}", case.expected, case.actual)
        }
    }

    /**
     * Generated situations, answered by the iOS tree. They catch a difference in a situation that
     * nobody thought to write down. The answers are never edited here: if this tree is right and iOS
     * is wrong, change lavasec-infra first.
     */
    @Test
    fun `every sampled situation is decided as iOS decides it`() {
        val cases = SharedContracts.read("recovery/scenarios/sampled/decide.json").list("scenarios").map(::decide)
        assertTrue("only ${cases.size} samples", cases.size > 1_000)
        val different = cases.filter { it.expected != it.actual }
        val first = different.firstOrNull() ?: return
        assertEquals("${different.size} of ${cases.size} samples differ, first ${first.id}", first.expected, first.actual)
    }

    private class Case(val id: String, val why: String?, val expected: Outcome, val actual: Outcome)

    private fun decide(scenario: JsonFields): Case {
        val id = checkNotNull(scenario.string("id"))
        val why = scenario.string("why")
        val record = record(scenario.list("dns"))
        val decision = RecoveryTree.decide(
            evidence(scenario.fields("evidence")), inputs(scenario.fields("inputs"), record), NOW,
        )
        // The incident is the record's own, so presentation and commands act on one identity.
        assertEquals(id, record.scope, decision.scope)
        val case = Case(id, why, expected(checkNotNull(scenario.fields("expect"))), outcome(decision))
        scenario.close()
        return case
    }

    private data class Outcome(
        val step: String,
        val owner: String?,
        val severity: String,
        val service: String,
        val resolverKind: String?,
        val action: String,
        val remaining: Int?,
        val retryAt: Long?,
    )

    private fun outcome(decision: RecoveryDecision) = Outcome(
        step = decision.step.label,
        owner = decision.step.owner?.word,
        severity = decision.severity.label,
        service = decision.service.label,
        resolverKind = when (val service = decision.service) {
            is DnsServiceEvidence.Served -> service.kind.word
            is DnsServiceEvidence.Verified -> service.kind.word
            DnsServiceEvidence.Checking, is DnsServiceEvidence.Uncovered -> null
        },
        action = decision.primaryAction.word,
        remaining = decision.budget?.remaining,
        retryAt = decision.budget?.retryAt,
    )

    private fun expected(fields: JsonFields): Outcome {
        val budget = fields.fields("budget")
        return Outcome(
            step = checkNotNull(fields.string("step")),
            owner = fields.string("owner"),
            severity = checkNotNull(fields.string("severity")),
            service = checkNotNull(fields.string("service")),
            resolverKind = fields.string("resolverKind"),
            action = checkNotNull(fields.string("action")),
            remaining = budget?.int("remaining"),
            retryAt = at(budget?.number("retryAt")),
        ).also {
            budget?.close()
            fields.close()
        }
    }

    private fun evidence(fields: JsonFields?): RecoveryEvidence {
        if (fields == null) return RecoveryEvidence(ResolverHealth(startedAt = NOW - 600_000))
        val chained = fields.boolean("isChained") ?: false
        val tunnel = fields.fields("tunnel")
        return RecoveryEvidence(
            health = health(fields.fields("health")),
            lifecycleIsActive = fields.boolean("lifecycleIsActive") ?: true,
            startupPhase = fields.word("startupPhase", StartupPhase::fromWord),
            pauseEndsAt = at(fields.number("pauseEndsAt")),
            isChained = chained,
            runtimeCondition = fields.word("runtimeCondition", RuntimeCondition::fromWord),
            tunnel = if (chained) tunnel?.let(::identity) ?: TunnelIdentity("provider", 1, 1, 1) else null,
        ).also { fields.close() }
    }

    private fun health(fields: JsonFields?): ResolverHealth {
        if (fields == null) return ResolverHealth(startedAt = NOW - 600_000)
        return ResolverHealth(
            startedAt = at(fields.number("startedAt")) ?: (NOW - 600_000),
            pathSatisfied = fields.boolean("pathSatisfied") ?: true,
            lastNetworkChangeAt = at(fields.number("lastNetworkChangeAt")),
            lastResolverIdentityChangeAt = at(fields.number("lastResolverIdentityChangeAt")),
            lastFailureReason = fields.string("lastFailureReason"),
            upstreamSuccessCount = fields.int("upstreamSuccessCount") ?: 0,
            upstreamFailureCount = fields.int("upstreamFailureCount") ?: 0,
            consecutiveUpstreamFailureCount = fields.int("consecutiveUpstreamFailureCount") ?: 0,
            lastUpstreamSuccessAt = at(fields.number("lastUpstreamSuccessAt")),
            lastUpstreamFailureAt = at(fields.number("lastUpstreamFailureAt")),
            lastPrimaryUpstreamSuccessAt = at(fields.number("lastPrimaryUpstreamSuccessAt")),
            lastEncryptedFallbackSuccessAt = at(fields.number("lastEncryptedFallbackSuccessAt")),
            deviceDnsFallbackModeActive = fields.boolean("deviceDNSFallbackModeActive") ?: false,
            lastDeviceDnsFallbackActivatedAt = at(fields.number("lastDeviceDNSFallbackActivatedAt")),
            lastProbeAt = at(fields.number("lastProbeAt")),
            lastProbeSucceeded = fields.boolean("lastProbeSucceeded"),
            lastProbeFailureReason = fields.string("lastProbeFailureReason"),
            consecutiveProbeFailureCount = fields.int("consecutiveProbeFailureCount") ?: 0,
            consecutiveRejectedProbeCount = fields.int("consecutiveRejectedProbeCount") ?: 0,
            lastResponseMilliseconds = fields.int("lastResponseMilliseconds"),
            consecutiveSlowResponseCount = fields.int("consecutiveSlowResponseCount") ?: 0,
            lastSlowResponseAt = at(fields.number("lastSlowResponseAt")),
        ).also { fields.close() }
    }

    private fun inputs(fields: JsonFields?, record: DnsServiceState): RecoveryInputs {
        if (fields == null) return RecoveryInputs(record)
        return RecoveryInputs(
            dns = record,
            pathSatisfied = fields.boolean("pathSatisfied") ?: true,
            confirmedDevice = fields.word("confirmedDevice", ResolverTier::fromWord),
            deviceCaptureOnCurrentRoute = fields.boolean("deviceCaptureOnCurrentRoute") ?: false,
            tunnelOnly = fields.boolean("tunnelOnly") ?: false,
            hasDeviceTier = fields.boolean("hasDeviceTier") ?: false,
            repairPermitted = fields.boolean("repairPermitted") ?: false,
            relaunchGuaranteed = fields.boolean("relaunchGuaranteed") ?: false,
            attempts = fields.numbers("attempts").orEmpty().map { checkNotNull(at(it)) },
            lastCommitted = at(fields.number("lastCommitted")),
            transition = fields.word("transition", RecoveryTransition::fromWord),
        ).also { fields.close() }
    }

    private fun record(changes: List<JsonFields>): DnsServiceState =
        changes.fold(DnsServiceState()) { record, fields ->
            val at = checkNotNull(at(fields.number("at")))
            val asked = record.checkpoint - (fields.int("checkpointsBehind") ?: 0)
            // For the log only: the tree does not read whether the resolver was silent or refused.
            fields.boolean("silent")
            val change = when (val word = fields.string("change")) {
                "answered" -> DnsServiceChange.Answered(answer(fields), fields.fields("over")?.let(::identity))
                "pathRepeated" -> DnsServiceChange.PathRepeated
                "lookupUnserved" -> DnsServiceChange.LookupUnserved(fields.word("device", ResolverTier::fromWord))
                "lookupUndelivered" -> DnsServiceChange.LookupUndelivered
                "probeFailed" -> DnsServiceChange.ProbeFailed(fields.word("device", ResolverTier::fromWord), asked)
                "checkFailed" -> DnsServiceChange.CheckFailed(asked)
                "reset" -> DnsServiceChange.Reset
                else -> error("the contract names a change that Android does not know: $word")
            }
            fields.close()
            record.after(change, at)
        }

    private fun answer(fields: JsonFields): DnsServiceEvidence {
        val tier = checkNotNull(fields.word("tier", ResolverTier::fromWord))
        val kind = checkNotNull(fields.word("kind", ResolverKind::fromWord))
        return when (val word = fields.string("answer")) {
            "served" -> DnsServiceEvidence.Served(tier, kind)
            "verified" -> DnsServiceEvidence.Verified(tier, kind)
            else -> error("unknown answer: $word")
        }
    }

    private fun identity(fields: JsonFields) = TunnelIdentity(
        provider = fields.string("provider") ?: "provider",
        session = fields.int("session")?.toLong() ?: 1,
        transport = fields.int("transport")?.toLong() ?: 1,
        epoch = fields.int("epoch")?.toLong() ?: 1,
    ).also { fields.close() }

    /** A contract word that this platform does not know fails the test instead of reading as absent. */
    private fun <T : Any> JsonFields.word(name: String, parse: (String) -> T?): T? =
        string(name)?.let { word -> parse(word) ?: error("$name has no Kotlin counterpart for \"$word\"") }

    private companion object {
        const val NOW = 2_000_000_000L

        /** The contract gives seconds relative to the decision, so a past event is negative. */
        fun at(offset: Double?): Long? = offset?.let { NOW + (it * 1_000).roundToLong() }
    }
}

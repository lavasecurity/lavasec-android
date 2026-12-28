package com.lavasec.app.foundation.recovery

import java.util.UUID

/** The tunnel an answer came through. A T0 answer proves nothing about any other tunnel. */
data class TunnelIdentity(
    val provider: String,
    val session: Long,
    val transport: Long,
    val epoch: Long,
)

/** Only T0 answers belong to one tunnel. Every other tier uses the physical path. */
val DnsServiceEvidence.isTunnelAnswer: Boolean
    get() = when (this) {
        is DnsServiceEvidence.Served -> tier == ResolverTier.TIER_ZERO && kind == ResolverKind.UPSTREAM
        is DnsServiceEvidence.Verified -> tier == ResolverTier.TIER_ZERO && kind == ResolverKind.UPSTREAM
        DnsServiceEvidence.Checking, is DnsServiceEvidence.Uncovered -> false
    }

/** The only causes that change the record. A caller reports what happened, never a status. */
sealed interface DnsServiceChange {
    data class Answered(val answer: DnsServiceEvidence, val over: TunnelIdentity? = null) : DnsServiceChange {
        init {
            require(answer is DnsServiceEvidence.Served || answer is DnsServiceEvidence.Verified) {
                "only a tier's answer is an answer"
            }
        }
    }

    data object PathRepeated : DnsServiceChange

    data class LookupUnserved(val device: ResolverTier?) : DnsServiceChange

    data object LookupUndelivered : DnsServiceChange

    /** [asked] is the [DnsServiceState.checkpoint] read when the probe began. */
    data class ProbeFailed(val device: ResolverTier?, val asked: Long) : DnsServiceChange

    /** [asked] is the [DnsServiceState.checkpoint] read when the check began. */
    data class CheckFailed(val asked: Long) : DnsServiceChange

    data object Reset : DnsServiceChange
}

/**
 * The one record of DNS service: the answer in use, any doubt about it, or when service was lost.
 *
 * One client lookup is evidence about one name, so it never withdraws an answer in use. It raises a
 * doubt, the tree orders a check, and the failed check takes the answer away. The shared cases in
 * `contracts/recovery/scenarios/decide` define every transition, and iOS runs the same cases.
 */
class DnsServiceState private constructor(
    private val phase: Phase,
    /** The incident. It changes with the evidence and on every reset, never with a doubt. */
    val scope: UUID,
    /** Moves with every answer and reset, so a check's failure can be older than the newest answer. */
    val checkpoint: Long,
) {
    constructor(scope: UUID = UUID.randomUUID()) : this(Phase.Checking, scope, 0L)

    /** [device] is the silent Device leg of the newest unserved lookup. */
    private data class Doubt(val since: Long, val unservedSince: Long? = null, val device: ResolverTier? = null)

    private sealed interface Phase {
        data object Checking : Phase
        data class Answer(val answer: DnsServiceEvidence, val over: TunnelIdentity?, val doubt: Doubt?) : Phase
        data class Lost(val device: ResolverTier?, val since: Long) : Phase
    }

    private val doubt: Doubt? get() = (phase as? Phase.Answer)?.doubt

    val evidence: DnsServiceEvidence
        get() = when (phase) {
            Phase.Checking -> DnsServiceEvidence.Checking
            is Phase.Answer -> phase.answer
            is Phase.Lost -> DnsServiceEvidence.Uncovered(phase.device)
        }

    /** The tunnel that carried a T0 answer. Null for every other state. */
    val answeredOver: TunnelIdentity? get() = (phase as? Phase.Answer)?.over

    /** When the answer in use became unproven. Null when it is proven or there is none. */
    val unprovenSince: Long? get() = doubt?.since

    /** When the first client lookup since the last answer went unserved. Null when none has. */
    val unservedSince: Long? get() = (phase as? Phase.Lost)?.since ?: doubt?.unservedSince

    /**
     * The record as it stands at [nowMillis], which is how the tree reads it. A doubt that nothing
     * settled within the bound ends like a failed check. The incident is the same one.
     */
    fun current(nowMillis: Long): DnsServiceState {
        val doubt = doubt ?: return this
        if (!RecoveryTree.probationHasExpired(doubt.since, nowMillis)) return this
        return DnsServiceState(afterFailedCheck(doubt), scope, checkpoint)
    }

    /** The only way DNS service changes. */
    fun after(change: DnsServiceChange, nowMillis: Long): DnsServiceState {
        val asked = when (change) {
            is DnsServiceChange.ProbeFailed -> change.asked
            is DnsServiceChange.CheckFailed -> change.asked
            else -> null
        }
        // Something newer than this check already described service, or its network is gone.
        if (asked != null && asked != checkpoint) return this

        val answer = phase as? Phase.Answer
        val next = when (change) {
            is DnsServiceChange.Answered ->
                Phase.Answer(change.answer, change.over.takeIf { change.answer.isTunnelAnswer }, doubt = null)
            // Later callbacks and late replies never extend the first doubt.
            DnsServiceChange.PathRepeated, DnsServiceChange.LookupUndelivered ->
                if (answer != null && answer.doubt == null) answer.copy(doubt = Doubt(since = nowMillis)) else phase
            is DnsServiceChange.LookupUnserved -> when (phase) {
                is Phase.Answer -> {
                    val doubt = phase.doubt ?: Doubt(since = nowMillis)
                    val lost = doubt.copy(unservedSince = doubt.unservedSince ?: nowMillis, device = change.device)
                    // Nothing proved the answer again within the bound, and clients are still unserved.
                    if (RecoveryTree.probationHasExpired(lost.since, nowMillis)) afterFailedCheck(lost)
                    else phase.copy(doubt = lost)
                }
                Phase.Checking -> Phase.Lost(change.device, nowMillis)
                is Phase.Lost -> phase.copy(device = change.device)
            }
            is DnsServiceChange.ProbeFailed -> when (phase) {
                is Phase.Answer ->
                    Phase.Lost(change.device ?: phase.doubt?.device, phase.doubt?.unservedSince ?: nowMillis)
                Phase.Checking -> Phase.Lost(change.device, nowMillis)
                // A synthetic check never replaces the Device leg that a client reported.
                is Phase.Lost -> phase
            }
            is DnsServiceChange.CheckFailed -> answer?.doubt?.let(::afterFailedCheck) ?: phase
            DnsServiceChange.Reset -> Phase.Checking
        }
        val moves = change is DnsServiceChange.Answered || change == DnsServiceChange.Reset
        val result = DnsServiceState(next, scope, if (moves) checkpoint + 1 else checkpoint)
        val sameIncident = change != DnsServiceChange.Reset && result.evidence == evidence
        return if (sameIncident) result else DnsServiceState(next, UUID.randomUUID(), result.checkpoint)
    }

    private fun afterFailedCheck(doubt: Doubt): Phase =
        doubt.unservedSince?.let { Phase.Lost(doubt.device, it) } ?: Phase.Checking

    /** The checkpoint only orders checks, so serving a lookup leaves an equal record. */
    override fun equals(other: Any?): Boolean =
        other is DnsServiceState && phase == other.phase && scope == other.scope

    override fun hashCode(): Int = 31 * phase.hashCode() + scope.hashCode()
}

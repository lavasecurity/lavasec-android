package com.lavasec.app.foundation.recovery

/**
 * What the health record says about the network and the selected resolver. Times are wall-clock
 * epoch milliseconds. `contracts/recovery/facts.json` defines each field.
 */
data class ResolverHealth(
    val startedAt: Long,
    val pathSatisfied: Boolean = true,
    val lastNetworkChangeAt: Long? = null,
    val lastResolverIdentityChangeAt: Long? = null,
    val lastFailureReason: String? = null,
    val upstreamSuccessCount: Int = 0,
    val upstreamFailureCount: Int = 0,
    val consecutiveUpstreamFailureCount: Int = 0,
    val lastUpstreamSuccessAt: Long? = null,
    val lastUpstreamFailureAt: Long? = null,
    val lastPrimaryUpstreamSuccessAt: Long? = null,
    val lastEncryptedFallbackSuccessAt: Long? = null,
    val deviceDnsFallbackModeActive: Boolean = false,
    val lastDeviceDnsFallbackActivatedAt: Long? = null,
    val lastProbeAt: Long? = null,
    val lastProbeSucceeded: Boolean? = null,
    val lastProbeFailureReason: String? = null,
    val consecutiveProbeFailureCount: Int = 0,
    val consecutiveRejectedProbeCount: Int = 0,
    val lastResponseMilliseconds: Int? = null,
    val consecutiveSlowResponseCount: Int = 0,
    val lastSlowResponseAt: Long? = null,
)

/**
 * The physical resolver's own severity. It can ask for a measurement and never authorizes an
 * action: only [RecoveryTree] does.
 */
internal object ResolverSeverity {
    const val REJECTED = "rejected-response"
    const val HTTP_STATUS = "http-status-failure"
    const val RECEIVE_FAILED = "receive-failed"

    /** Reasons that can mean a wedge. Any other reason never escalates. */
    private val RESTART_REASONS = setOf(
        "timeout", HTTP_STATUS, "backed-off", RECEIVE_FAILED, "send-failed", "socket-unavailable", REJECTED,
    )

    fun assess(health: ResolverHealth, nowMillis: Long): ConnectivitySeverity = when {
        !health.pathSatisfied -> ConnectivitySeverity.NETWORK_UNAVAILABLE
        isRestartWorthy(health, nowMillis) -> ConnectivitySeverity.NEEDS_RECONNECT
        usesDeviceFallback(health) -> ConnectivitySeverity.USING_DEVICE_DNS_FALLBACK
        encryptedFallbackCovers(health, nowMillis) -> ConnectivitySeverity.USING_ENCRYPTED_FALLBACK
        isSlow(health) -> ConnectivitySeverity.DNS_SLOW
        // A current failed probe never reads as healthy, whatever a fallback carries.
        hasUncoveredFailedProbe(health) -> ConnectivitySeverity.RECOVERING
        else -> ConnectivitySeverity.HEALTHY
    }

    private fun isRestartWorthy(health: ResolverHealth, nowMillis: Long): Boolean {
        val failedProbe = hasUncoveredFailedProbe(health)
        // A resolver that is reachable but refuses is never masked by fallback traffic, so this is first.
        if (failedProbe && health.consecutiveRejectedProbeCount >= RecoveryBounds.FAILURE_THRESHOLD) return true
        if (encryptedFallbackCovers(health, nowMillis)) return false
        // An HTTP status asks for server backoff, not repair.
        if (probeFailureReason(health) != HTTP_STATUS && failedProbe &&
            health.consecutiveProbeFailureCount >= RecoveryBounds.FAILURE_THRESHOLD
        ) {
            return true
        }
        val reason = health.lastFailureReason
        if (reason == null || reason == HTTP_STATUS || reason !in RESTART_REASONS) return false
        if (health.consecutiveUpstreamFailureCount < RecoveryBounds.FAILURE_THRESHOLD) return false
        val failureAt = health.lastUpstreamFailureAt
            ?: return health.upstreamFailureCount > 0 && health.upstreamSuccessCount == 0
        if (health.lastUpstreamSuccessAt != null && health.lastUpstreamSuccessAt >= failureAt) return false
        return health.lastNetworkChangeAt == null || failureAt >= health.lastNetworkChangeAt
    }

    private fun probeFailureReason(health: ResolverHealth): String? =
        health.lastProbeFailureReason ?: health.lastFailureReason

    /** A network or resolver change starts a new context. Older evidence describes something else. */
    private fun contextStart(health: ResolverHealth): Long =
        listOfNotNull(health.lastNetworkChangeAt, health.lastResolverIdentityChangeAt).maxOrNull() ?: health.startedAt

    private fun hasUncoveredFailedProbe(health: ResolverHealth): Boolean {
        val probeAt = health.lastProbeAt ?: return false
        if (health.lastProbeSucceeded != false || health.consecutiveProbeFailureCount < 1) return false
        if (probeAt < contextStart(health)) return false
        if (health.deviceDnsFallbackModeActive && health.lastFailureReason == null) return false
        val reason = probeFailureReason(health)
        if (reason != null && reason !in RESTART_REASONS) return false
        if (health.lastDeviceDnsFallbackActivatedAt != null && health.lastDeviceDnsFallbackActivatedAt >= probeAt) {
            return false
        }
        // Only the selected resolver's own answer clears its failed probe. A fallback's does not.
        return health.lastPrimaryUpstreamSuccessAt == null || health.lastPrimaryUpstreamSuccessAt < probeAt
    }

    /** Coverage has no age limit: an idle tunnel is not a failing one. A clock that stepped back cannot create it. */
    private fun encryptedFallbackCovers(health: ResolverHealth, nowMillis: Long): Boolean {
        if (!hasUncoveredFailedProbe(health) || health.consecutiveRejectedProbeCount != 0) return false
        val reason = probeFailureReason(health)
        if (reason != null && (reason == REJECTED || reason !in RESTART_REASONS)) return false
        val carriedAt = health.lastEncryptedFallbackSuccessAt ?: return false
        return carriedAt >= contextStart(health) && carriedAt <= nowMillis
    }

    private fun usesDeviceFallback(health: ResolverHealth): Boolean {
        if (!health.deviceDnsFallbackModeActive) return false
        val activatedAt = health.lastDeviceDnsFallbackActivatedAt ?: return false
        if (activatedAt < (health.lastNetworkChangeAt ?: health.startedAt)) return false
        val failureAt = health.lastUpstreamFailureAt
        val successAt = health.lastUpstreamSuccessAt
        return failureAt == null || successAt == null || failureAt <= successAt
    }

    private fun isSlow(health: ResolverHealth): Boolean {
        if (health.consecutiveSlowResponseCount < RecoveryBounds.FAILURE_THRESHOLD) return false
        if ((health.lastResponseMilliseconds ?: 0) < RecoveryBounds.SLOW_RESPONSE_MILLISECONDS) return false
        val slowAt = health.lastSlowResponseAt ?: return false
        if (health.lastUpstreamSuccessAt != null && health.lastUpstreamSuccessAt < slowAt) return false
        if (health.lastUpstreamFailureAt != null && health.lastUpstreamFailureAt > slowAt) return false
        return health.lastNetworkChangeAt == null || slowAt >= health.lastNetworkChangeAt
    }
}

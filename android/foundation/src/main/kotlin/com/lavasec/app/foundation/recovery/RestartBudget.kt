package com.lavasec.app.foundation.recovery

/** How many automatic restarts are left in the window, and when the next one may run. */
data class RestartBudget(
    val remaining: Int,
    /** Null when a restart may run now. */
    val retryAt: Long?,
) {
    companion object {
        private const val SECOND = 1_000L

        /**
         * All reasons share one [attempts] history, because a restart is one scarce resource. The cap
         * depends on the reason, so changing to a lower cap can need more than one attempt to expire.
         */
        fun of(reason: RestartReason, attempts: List<Long>, lastCommitted: Long?, nowMillis: Long): RestartBudget {
            val cap = when (reason) {
                RestartReason.WEDGE -> RecoveryBounds.WEDGE_RESTART_CAP
                RestartReason.DEVICE_DNS_RECAPTURE -> RecoveryBounds.DEVICE_DNS_RECAPTURE_RESTART_CAP
            }
            // A clock that stepped back cannot erase history: a future attempt counts as one made now.
            val recent = attempts.map { minOf(it, nowMillis) }
                .filter { nowMillis - it < RecoveryBounds.RESTART_WINDOW_SECONDS * SECOND }
                .sorted()
            var eligible = nowMillis
            listOfNotNull(recent.lastOrNull(), lastCommitted?.let { minOf(it, nowMillis) }).maxOrNull()?.let {
                eligible = maxOf(eligible, it + RecoveryBounds.RESTART_COOLDOWN_SECONDS * SECOND)
            }
            if (recent.size >= cap) {
                eligible = maxOf(eligible, recent[recent.size - cap] + RecoveryBounds.RESTART_WINDOW_SECONDS * SECOND)
            }
            return RestartBudget(maxOf(0, cap - recent.size), eligible.takeIf { it > nowMillis })
        }
    }
}

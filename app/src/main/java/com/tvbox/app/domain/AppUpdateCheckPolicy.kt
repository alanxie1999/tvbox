package com.tvbox.app.domain

/** Minimum gap between automatic update checks after a successful check. */
const val APP_UPDATE_RECHECK_INTERVAL_MS: Long = 6L * 60 * 60 * 1000

/**
 * After a failed check (e.g. the network was not ready yet when the TV box
 * booted) retry sooner, so a transient failure does not silence update
 * prompts for the full interval.
 */
const val APP_UPDATE_FAILED_RETRY_INTERVAL_MS: Long = 30L * 60 * 1000

/**
 * Whether an automatic (startup / return-to-foreground) update check should
 * run now. [lastAttemptAtMs] is the persisted time of the previous attempt,
 * 0 when never checked. A clock that moved backwards also allows a check.
 */
fun shouldRecheckAppUpdate(
    nowMs: Long,
    lastAttemptAtMs: Long,
    lastAttemptSucceeded: Boolean,
): Boolean {
    if (lastAttemptAtMs <= 0L || lastAttemptAtMs > nowMs) return true
    val interval = if (lastAttemptSucceeded) {
        APP_UPDATE_RECHECK_INTERVAL_MS
    } else {
        APP_UPDATE_FAILED_RETRY_INTERVAL_MS
    }
    return nowMs - lastAttemptAtMs >= interval
}

/**
 * Whether an automatically discovered update should pop the dialog. The same
 * version the user already dismissed in this process stays quiet; a newer
 * version (or a forced update) prompts again.
 */
fun shouldPromptAppUpdate(
    updateVersionCode: Long,
    dismissedVersionCode: Long?,
    force: Boolean,
): Boolean = force || dismissedVersionCode == null || updateVersionCode > dismissedVersionCode

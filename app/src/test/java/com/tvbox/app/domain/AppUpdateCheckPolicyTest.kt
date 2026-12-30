package com.tvbox.app.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckPolicyTest {
    private val hour = 60L * 60 * 1000
    private val now = 1_800_000_000_000L

    @Test
    fun neverCheckedAlwaysRechecks() {
        assertTrue(shouldRecheckAppUpdate(now, lastAttemptAtMs = 0L, lastAttemptSucceeded = false))
        assertTrue(shouldRecheckAppUpdate(now, lastAttemptAtMs = 0L, lastAttemptSucceeded = true))
    }

    @Test
    fun successfulCheckThrottlesForSixHours() {
        assertFalse(shouldRecheckAppUpdate(now, now - hour, lastAttemptSucceeded = true))
        assertFalse(shouldRecheckAppUpdate(now, now - 6 * hour + 1, lastAttemptSucceeded = true))
        assertTrue(shouldRecheckAppUpdate(now, now - 6 * hour, lastAttemptSucceeded = true))
        assertTrue(shouldRecheckAppUpdate(now, now - 24 * hour, lastAttemptSucceeded = true))
    }

    @Test
    fun failedCheckRetriesAfterThirtyMinutes() {
        assertFalse(shouldRecheckAppUpdate(now, now - 10 * 60 * 1000, lastAttemptSucceeded = false))
        assertTrue(shouldRecheckAppUpdate(now, now - 30 * 60 * 1000, lastAttemptSucceeded = false))
        assertTrue(shouldRecheckAppUpdate(now, now - hour, lastAttemptSucceeded = false))
    }

    @Test
    fun clockMovedBackwardsAllowsRecheck() {
        assertTrue(shouldRecheckAppUpdate(now, now + 24 * hour, lastAttemptSucceeded = true))
    }

    @Test
    fun dismissedVersionStaysQuietInSameProcess() {
        assertFalse(shouldPromptAppUpdate(10514, dismissedVersionCode = 10514, force = false))
        assertFalse(shouldPromptAppUpdate(10513, dismissedVersionCode = 10514, force = false))
    }

    @Test
    fun newerVersionPromptsAgain() {
        assertTrue(shouldPromptAppUpdate(10515, dismissedVersionCode = 10514, force = false))
        assertTrue(shouldPromptAppUpdate(10514, dismissedVersionCode = null, force = false))
    }

    @Test
    fun forcedUpdateAlwaysPrompts() {
        assertTrue(shouldPromptAppUpdate(10514, dismissedVersionCode = 10514, force = true))
    }
}

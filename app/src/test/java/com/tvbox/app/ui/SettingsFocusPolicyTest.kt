package com.tvbox.app.ui

import androidx.compose.ui.focus.FocusDirection
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsFocusPolicyTest {
    @Test
    fun directionalExitsAreCancelled() {
        listOf(
            FocusDirection.Left, FocusDirection.Right,
            FocusDirection.Up, FocusDirection.Down,
            FocusDirection.Next, FocusDirection.Previous,
        ).forEach { direction ->
            assertTrue(
                "direction $direction must stay in the content panel",
                SettingsFocusPolicy.shouldCancelContentExit(direction, allowExitToRail = false),
            )
        }
    }

    @Test
    fun programmaticRequestsAreAllowed() {
        // The Left-key handler and subpage entry/exit use requestFocus(),
        // which exits with Enter/Exit; cancelling those trapped focus.
        assertFalse(SettingsFocusPolicy.shouldCancelContentExit(FocusDirection.Enter, false))
        assertFalse(SettingsFocusPolicy.shouldCancelContentExit(FocusDirection.Exit, false))
    }

    @Test
    fun armedLeftKeyExitIsAllowed() {
        assertFalse(
            SettingsFocusPolicy.shouldCancelContentExit(FocusDirection.Left, allowExitToRail = true),
        )
    }
}

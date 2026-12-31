package com.tvbox.app.ui

import androidx.compose.ui.focus.FocusDirection

/**
 * Decides whether focus may leave the settings content panel.
 *
 * Directional exits (remote D-pad search, tab order, and focus eviction when a
 * row is removed) are cancelled so focus is never thrown to the category rail
 * or the Back button by accident. Programmatic requests (Enter/Exit, e.g. the
 * Left-key handler requesting the current category, or entering advanced
 * playback) are allowed, as is an exit explicitly armed by the Left key.
 */
internal object SettingsFocusPolicy {
    fun shouldCancelContentExit(direction: FocusDirection, allowExitToRail: Boolean): Boolean {
        if (allowExitToRail) return false
        return when (direction) {
            FocusDirection.Enter, FocusDirection.Exit -> false
            else -> true
        }
    }
}

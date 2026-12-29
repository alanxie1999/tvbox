package com.tvbox.app.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceModeResolutionTest {
    @Test fun firstLaunchFollowsDetectedHardware() {
        assertEquals(DeviceMode.Mobile, resolveDeviceMode(null, false, DeviceMode.Mobile))
        assertEquals(DeviceMode.Television, resolveDeviceMode(null, false, DeviceMode.Television))
        assertEquals(DeviceMode.Mobile, resolveDeviceMode("bogus", false, DeviceMode.Mobile))
    }

    @Test fun legacyStoredDefaultDoesNotBlockPhoneMigration() {
        // Old versions persisted the Television default without a user choice.
        assertEquals(DeviceMode.Mobile, resolveDeviceMode("tv", false, DeviceMode.Mobile))
        assertEquals(DeviceMode.Television, resolveDeviceMode("mobile", false, DeviceMode.Television))
    }

    @Test fun explicitUserChoiceAlwaysWins() {
        assertEquals(DeviceMode.Television, resolveDeviceMode("tv", true, DeviceMode.Mobile))
        assertEquals(DeviceMode.Mobile, resolveDeviceMode("mobile", true, DeviceMode.Television))
        assertEquals(
            DeviceMode.Television,
            resolveDeviceMode("tv", true, DeviceMode.Mobile, flavorDefault = DeviceMode.Mobile),
        )
    }

    @Test fun mobileFlavorDefaultsToMobileUnlessUserChose() {
        assertEquals(
            DeviceMode.Mobile,
            resolveDeviceMode(null, false, DeviceMode.Television, flavorDefault = DeviceMode.Mobile),
        )
        assertEquals(
            DeviceMode.Mobile,
            resolveDeviceMode("tv", false, DeviceMode.Television, flavorDefault = DeviceMode.Mobile),
        )
        // TV flavor defaults to Television even when the box does not report
        // a television uiMode/leanback feature (detected as Mobile).
        assertEquals(
            DeviceMode.Television,
            resolveDeviceMode(null, false, DeviceMode.Mobile, flavorDefault = DeviceMode.Television),
        )
        assertEquals(
            DeviceMode.Television,
            resolveDeviceMode("mobile", false, DeviceMode.Mobile, flavorDefault = DeviceMode.Television),
        )
        assertEquals(
            DeviceMode.Television,
            resolveDeviceMode(null, false, DeviceMode.Television, flavorDefault = DeviceMode.Television),
        )
    }
}

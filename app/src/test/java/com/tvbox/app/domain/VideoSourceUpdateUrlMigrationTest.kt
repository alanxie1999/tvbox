package com.tvbox.app.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoSourceUpdateUrlMigrationTest {
    @Test
    fun legacyDefaultMigratesToNewDefault() {
        assertEquals(
            DEFAULT_VIDEO_SOURCE_UPDATE_URL,
            migrateVideoSourceUpdateUrl(LEGACY_DEFAULT_VIDEO_SOURCE_UPDATE_URL),
        )
        assertEquals(
            DEFAULT_VIDEO_SOURCE_UPDATE_URL,
            migrateVideoSourceUpdateUrl("  $LEGACY_DEFAULT_VIDEO_SOURCE_UPDATE_URL  "),
        )
        assertEquals(
            DEFAULT_VIDEO_SOURCE_UPDATE_URL,
            migrateVideoSourceUpdateUrl(LEGACY_DEFAULT_VIDEO_SOURCE_UPDATE_URL_CC_CD),
        )
        assertEquals(
            DEFAULT_VIDEO_SOURCE_UPDATE_URL,
            migrateVideoSourceUpdateUrl("  $LEGACY_DEFAULT_VIDEO_SOURCE_UPDATE_URL_CC_CD  "),
        )
        assertEquals(
            DEFAULT_VIDEO_SOURCE_UPDATE_URL,
            migrateVideoSourceUpdateUrl(LEGACY_DEFAULT_VIDEO_SOURCE_UPDATE_URL_TV),
        )
        assertEquals(
            DEFAULT_VIDEO_SOURCE_UPDATE_URL,
            migrateVideoSourceUpdateUrl("  $LEGACY_DEFAULT_VIDEO_SOURCE_UPDATE_URL_TV  "),
        )
        assertEquals("https://mv.tvv.ddns.ge", DEFAULT_VIDEO_SOURCE_UPDATE_URL)
        assertEquals("https://tv.tvv.ddns.ge", DEFAULT_LIVE_SOURCE_UPDATE_URL)
    }

    @Test
    fun customAddressIsKeptAndBlankFallsBackToDefault() {
        assertEquals(
            "https://example.test/my.json",
            migrateVideoSourceUpdateUrl("https://example.test/my.json"),
        )
        assertEquals(DEFAULT_VIDEO_SOURCE_UPDATE_URL, migrateVideoSourceUpdateUrl(null))
        assertEquals(DEFAULT_VIDEO_SOURCE_UPDATE_URL, migrateVideoSourceUpdateUrl("  "))
        assertEquals(
            DEFAULT_VIDEO_SOURCE_UPDATE_URL,
            migrateVideoSourceUpdateUrl(DEFAULT_VIDEO_SOURCE_UPDATE_URL),
        )
    }
}

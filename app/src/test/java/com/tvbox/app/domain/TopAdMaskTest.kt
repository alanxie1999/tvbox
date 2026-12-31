package com.tvbox.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TopAdMaskTest {
    @Test fun maskIsOffByDefaultWithEightPercentHeight() {
        val settings = AppSettings()
        assertEquals(TopAdMaskMode.Off, settings.topAdMaskMode)
        assertEquals(8, settings.topAdMaskHeightPercent)
    }

    @Test fun unifiedModeMigrationKeepsExistingMasks() {
        // Smart wins regardless of the old bottom switch.
        assertEquals(TopAdMaskMode.Smart, TopAdMaskMode.unified(TopAdMaskMode.Smart, true))
        assertEquals(TopAdMaskMode.Smart, TopAdMaskMode.unified(TopAdMaskMode.Smart, false))
        // Any manual mask becomes unified Manual (nothing lost).
        assertEquals(TopAdMaskMode.Manual, TopAdMaskMode.unified(TopAdMaskMode.Manual, false))
        assertEquals(TopAdMaskMode.Manual, TopAdMaskMode.unified(TopAdMaskMode.Off, true))
        assertEquals(TopAdMaskMode.Off, TopAdMaskMode.unified(TopAdMaskMode.Off, false))
    }

    @Test fun heightPercentSnapsToSelectableSteps() {
        assertEquals(6, normalizedTopAdMaskHeightPercent(0))
        assertEquals(6, normalizedTopAdMaskHeightPercent(7))
        assertEquals(8, normalizedTopAdMaskHeightPercent(8))
        assertEquals(10, normalizedTopAdMaskHeightPercent(11))
        assertEquals(12, normalizedTopAdMaskHeightPercent(99))
    }

    @Test fun marqueeMatcherHitsGamblingAndUrlButNotProgrammeText() {
        // Strong keyword alone triggers, height covers the text line.
        assertEquals(8, MarqueeAdMatcher.evaluate(listOf(TopStripTextLine("澳门新葡京娱乐城", 7f))))
        // URL alone in the top strip triggers.
        assertEquals(6, MarqueeAdMatcher.evaluate(listOf(TopStripTextLine("www.abc123.com", 5f))))
        assertEquals(10, MarqueeAdMatcher.evaluate(listOf(TopStripTextLine("官方直营 abc.xyz 提款到账", 9f))))
        // Programme title / channel logo / weak words alone do not trigger.
        assertNull(MarqueeAdMatcher.evaluate(listOf(TopStripTextLine("澳门风云", 6f))))
        assertNull(MarqueeAdMatcher.evaluate(listOf(TopStripTextLine("CCTV 电影频道", 6f))))
        assertNull(MarqueeAdMatcher.evaluate(listOf(TopStripTextLine("真人秀 官方花絮", 6f))))
        assertNull(MarqueeAdMatcher.evaluate(emptyList()))
    }

    @Test fun bottomMatcherHitsWideMarqueeButNotSubtitles() {
        // Wide marquee across the bottom triggers; height covers from its top edge.
        assertEquals(8, MarqueeAdMatcher.evaluateBottom(
            listOf(TopStripTextLine("澳门新葡京 www.abc123.com", 93f, widthFraction = 0.9f)),
        ))
        // Centred subtitle lines never trigger, even with gambling words in dialogue.
        assertNull(MarqueeAdMatcher.evaluateBottom(
            listOf(TopStripTextLine("我们去澳门新葡京吧", 93f, widthFraction = 0.3f)),
        ))
        assertNull(MarqueeAdMatcher.evaluateBottom(
            listOf(TopStripTextLine("你到底想说什么", 93f, widthFraction = 0.9f)),
        ))
    }

    @Test fun maskHeightPxScalesWithContainerAndHonoursSwitch() {
        assertEquals(0, topAdMaskHeightPx(1080, enabled = false, percent = 8))
        assertEquals(86, topAdMaskHeightPx(1080, enabled = true, percent = 8))
        assertEquals(64, topAdMaskHeightPx(1080, enabled = true, percent = 6))
        assertEquals(129, topAdMaskHeightPx(1080, enabled = true, percent = 12))
        assertEquals(0, topAdMaskHeightPx(0, enabled = true, percent = 8))
    }
}

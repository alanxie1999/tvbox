package com.tvbox.app.domain

import kotlin.math.abs

/** Top burned-in marquee ad mask: off, always on, or OCR-detected per playback. */
enum class TopAdMaskMode(val storageKey: String, val displayName: String) {
    Off("off", "关闭"),
    Manual("manual", "手动开"),
    Smart("smart", "智能检测"),
    ;

    companion object {
        fun fromStorageKey(value: String?, legacyEnabled: Boolean = false): TopAdMaskMode =
            entries.firstOrNull { it.storageKey == value }
                ?: if (legacyEnabled) Manual else Off

        /**
         * Single-switch migration: smart wins; any manual mask (top manual
         * or the old separate bottom switch) becomes unified Manual so no
         * existing mask is lost; otherwise Off.
         */
        fun unified(storedMode: TopAdMaskMode, legacyBottomEnabled: Boolean): TopAdMaskMode =
            when {
                storedMode == Smart -> Smart
                storedMode == Manual || legacyBottomEnabled -> Manual
                else -> Off
            }
    }
}

/** Selectable top ad-mask heights, as a percentage of the video area height. */
val TOP_AD_MASK_HEIGHT_PERCENTS = listOf(6, 8, 10, 12)
const val DEFAULT_TOP_AD_MASK_HEIGHT_PERCENT = 8

/** Snap a stored/requested mask height to the nearest selectable step. */
fun normalizedTopAdMaskHeightPercent(percent: Int): Int =
    TOP_AD_MASK_HEIGHT_PERCENTS.minByOrNull { abs(it - percent) }
        ?: DEFAULT_TOP_AD_MASK_HEIGHT_PERCENT

/** Smallest selectable step that covers [bottomPercent] of the frame height. */
fun topAdMaskPercentCovering(bottomPercent: Float): Int =
    TOP_AD_MASK_HEIGHT_PERCENTS.firstOrNull { it >= bottomPercent } ?: TOP_AD_MASK_HEIGHT_PERCENTS.last()

/** Mask height in px for a video area of [containerHeightPx]; 0 when disabled. */
fun topAdMaskHeightPx(containerHeightPx: Int, enabled: Boolean, percent: Int): Int {
    if (!enabled || containerHeightPx <= 0) return 0
    return containerHeightPx * normalizedTopAdMaskHeightPercent(percent) / 100
}

/** One OCR line from the top strip; [bottomPercent] is its bottom edge as % of frame height. */
data class TopStripTextLine(val text: String, val bottomPercent: Float, val widthFraction: Float = 1f)

object MarqueeAdMatcher {
    // Specific gambling brands/phrases: a hit alone in the top strip triggers.
    private val strongKeywords = listOf(
        "新葡京", "威尼斯人", "澳门威尼斯", "娱乐城", "百家乐", "官方直营",
        "大额无忧", "提款到账", "真人娱乐", "博彩", "赌场", "下注", "首存",
        "注册送", "免费彩金", "棋牌游戏",
    )
    // Ambiguous alone (could be programme text); need a URL alongside.
    private val weakKeywords = listOf(
        "澳门", "提款", "到账", "真人", "官方", "直营", "娱乐", "会员", "优惠", "返水",
    )
    private val urlPattern = Regex(
        """(?i)(www\.|https?://)?[a-z0-9][a-z0-9-]{1,30}\.(com|net|xyz|top|vip|cc|io|me|site|online|club|live|bet|casino)([/:?#\s]|$)""",
    )

    /**
     * Returns the mask height percent if the top-strip lines look like a
     * burned-in marquee ad, else null. Rules, to avoid false opens on
     * programme titles/channel logos: a strong gambling keyword alone
     * triggers; a URL triggers alone (a domain burned into the top strip
     * is an ad, not programme content) or with a weak keyword; weak
     * keywords alone never trigger.
     */
    fun evaluate(lines: List<TopStripTextLine>): Int? {
        val hits = lines.filter { isMarqueeText(it.text) }
        if (hits.isEmpty()) return null
        return topAdMaskPercentCovering(hits.maxOf { it.bottomPercent } + 1f)
    }

    /**
     * Bottom strip: subtitles live here, so besides the keyword/URL rule a
     * hit must span a wide horizontal band (marquees run across the frame;
     * subtitles are centred short lines). [TopStripTextLine.bottomPercent]
     * here carries the line's top edge as % of frame height.
     */
    fun evaluateBottom(lines: List<TopStripTextLine>): Int? {
        val hits = lines.filter { it.widthFraction >= BOTTOM_MIN_WIDTH_FRACTION && isMarqueeText(it.text) }
        if (hits.isEmpty()) return null
        val topEdgePercent = hits.minOf { it.bottomPercent }
        return topAdMaskPercentCovering(100f - topEdgePercent + 1f)
    }

    private fun isMarqueeText(raw: String): Boolean {
        val text = raw.replace(" ", "").replace("　", "")
        if (text.isEmpty()) return false
        return strongKeywords.any { it in text } || urlPattern.containsMatchIn(text)
    }

    private const val BOTTOM_MIN_WIDTH_FRACTION = 0.45f
}

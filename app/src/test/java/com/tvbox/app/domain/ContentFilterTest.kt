package com.tvbox.app.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentFilterTest {
    @Test
    fun blocksEthicsAndMovieCommentaryWithoutBlockingLetterX() {
        assertTrue(isBlockedContent("伦理片"))
        assertTrue(isBlockedContent("热门电影解说"))
        assertTrue(isBlockedContent(null, "电影解说", "正常片名"))
        assertFalse(isBlockedContent("Example Drama X", "动作片"))
        assertFalse(isBlockedContent("正常电影", null))
    }

    @Test
    fun blocksSanjiAndEthicsCategoryNameVariantsOnly() {
        assertTrue(isBlockedCategoryName("三级片"))
        assertTrue(isBlockedCategoryName("三级"))
        assertTrue(isBlockedCategoryName("三 級 片"))
        assertTrue(isBlockedCategoryName("伦理片"))
        assertTrue(isBlockedCategoryName("伦理剧"))
        assertTrue(isBlockedCategoryName("倫理電影"))
        assertTrue(isBlockedCategoryName(null, "伦理"))
        assertFalse(isBlockedCategoryName("动作片"))
        assertFalse(isBlockedCategoryName("电视剧"))
        assertFalse(isBlockedCategoryName("纪录片", null))
        assertFalse(isBlockedCategoryName(""))
    }
}

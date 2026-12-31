package com.tvbox.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrModelPackTest {
    @Test
    fun `selects first supported abi in device preference order`() {
        assertEquals(
            "arm64-v8a",
            selectOcrModelPack(listOf("arm64-v8a", "armeabi-v7a"))?.abi,
        )
        assertEquals(
            "armeabi-v7a",
            selectOcrModelPack(listOf("armeabi-v7a", "armeabi"))?.abi,
        )
        assertNull(selectOcrModelPack(listOf("x86_64", "x86")))
        assertNull(selectOcrModelPack(emptyList()))
    }

    @Test
    fun `pack download url points at release asset`() {
        val pack = selectOcrModelPack(listOf("arm64-v8a"))!!
        assertTrue(pack.downloadUrl.endsWith("/ocr-model-arm64-v8a.zip"))
        assertTrue(pack.downloadUrl.contains("/releases/download/$OCR_MODEL_RELEASE_TAG/"))
    }

    @Test
    fun `state display text covers download lifecycle`() {
        val pack = OcrModelPack("arm64-v8a", "ocr-model-arm64-v8a.zip", 10_485_760L, "abc")
        assertTrue(OcrModelState.NotDownloaded.displayText(pack).contains("10.0 MB"))
        assertTrue(OcrModelState.Downloading(42).displayText(pack).contains("42%"))
        assertEquals("智能识别模型已就绪", OcrModelState.Ready.displayText(pack))
        assertTrue(OcrModelState.Failed("x").displayText(pack).contains("重试"))
        assertTrue(OcrModelState.Unsupported.displayText(null).contains("不支持"))
    }
}

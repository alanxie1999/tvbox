package com.tvbox.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class AppUpdateManifestFallbackTest {

    @Test
    fun tvManifestUrlsKeepPrimaryFirstThenMirrors() {
        val urls = appUpdateManifestUrls(
            "https://raw.githubusercontent.com/alanxie1999/tvbox/main/update.json",
        )
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/alanxie1999/tvbox/main/update.json",
                "https://cdn.jsdelivr.net/gh/alanxie1999/tvbox@main/update.json",
                "https://fastly.jsdelivr.net/gh/alanxie1999/tvbox@main/update.json",
            ),
            urls,
        )
    }

    @Test
    fun mobileManifestUrlsUseMobileFileName() {
        val urls = appUpdateManifestUrls(
            "https://raw.githubusercontent.com/alanxie1999/tvbox/main/update-mobile.json",
        )
        assertTrue(urls.all { it.endsWith("/update-mobile.json") })
        assertEquals(3, urls.size)
    }

    @Test
    fun primarySuccessDoesNotTryMirrors() {
        val tried = mutableListOf<String>()
        val result = fetchAppUpdateManifestWithFallback(
            listOf("https://primary/update.json", "https://mirror/update.json"),
        ) { url ->
            tried += url
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf("https://primary/update.json"), tried)
    }

    @Test
    fun primaryFailureFallsBackToMirrorInOrder() {
        val tried = mutableListOf<String>()
        val failures = mutableListOf<String>()
        val result = fetchAppUpdateManifestWithFallback(
            listOf("https://primary/update.json", "https://cdn/update.json", "https://fastly/update.json"),
            onFailure = { url, _ -> failures += url },
        ) { url ->
            tried += url
            if (url.contains("primary")) throw IOException("Connection reset by peer")
            "mirror-ok"
        }
        assertEquals("mirror-ok", result)
        assertEquals(listOf("https://primary/update.json", "https://cdn/update.json"), tried)
        assertEquals(listOf("https://primary/update.json"), failures)
    }

    @Test
    fun allFailuresThrowFriendlyMessageKeepingCause() {
        try {
            fetchAppUpdateManifestWithFallback(
                listOf("https://primary/update.json", "https://cdn/update.json"),
            ) { throw IOException("SSL handshake aborted: Connection reset by peer") }
            fail("expected IOException")
        } catch (error: IOException) {
            assertEquals("检查更新失败：网络连接被重置，请稍后重试", error.message)
            assertTrue(error.cause?.message?.contains("SSL") == true)
        }
    }

    @Test
    fun failureMessagesAreFriendlyChinese() {
        assertEquals(
            "检查更新失败：网络连接超时，请稍后重试",
            appUpdateCheckFailureMessage(IOException("timeout")),
        )
        assertEquals(
            "检查更新失败：更新服务器返回异常（404），请稍后重试",
            appUpdateCheckFailureMessage(IOException("更新检查失败：404")),
        )
        assertEquals(
            "更新下载失败：网络连接被重置，请稍后重试",
            appUpdateDownloadFailureMessage(IOException("Connection reset by peer")),
        )
        // Already-friendly download messages pass through unchanged.
        assertEquals(
            "设备存储空间不足，请清理后重试",
            appUpdateDownloadFailureMessage(IOException("设备存储空间不足，请清理后重试")),
        )
    }
}

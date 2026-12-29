package com.tvbox.app.data

import com.tvbox.app.domain.LiveChannel
import com.tvbox.app.domain.TvSourceSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LiveSourceCatalogRepositoryTest {
    @Test
    fun parsesM3uAndTxtPlaylists() {
        val m3u = decodeLiveSourceCatalog(
            "#EXTM3U\n#EXTINF:-1 group-title=\"央视\",CCTV-1\nhttps://example.test/cctv1\n" +
                "#EXTINF:-1 group-title=\"卫视\",湖南卫视\nhttps://example.test/hunan\n",
        )
        assertEquals(listOf("CCTV-1", "湖南卫视"), m3u.map { it.name })
        assertEquals(listOf("央视", "卫视"), m3u.map { it.groupName })

        val txt = decodeLiveSourceCatalog(
            "央视,#genre#\nCCTV-1,https://example.test/cctv1\n卫视,#genre#\n湖南卫视,https://example.test/hunan\n",
        )
        assertEquals(listOf("CCTV-1", "湖南卫视"), txt.map { it.name })
        assertEquals(listOf("央视", "卫视"), txt.map { it.groupName })
    }

    @Test
    fun videoSourceJsonIsAParseFailureNotACrash() {
        val error = assertThrows(IOException::class.java) {
            decodeLiveSourceCatalog("""{"revision":5,"sources":[{"id":"a","name":"A","baseUrls":["https://example.test/"]}]}""")
        }
        assertTrue(error.message!!.contains("解析失败"))
    }

    @Test
    fun refreshCachesWithEtagAndSkipsWithin24Hours() = runBlocking {
        val fixture = Fixture()
        fixture.responses += LiveSourceCatalogResponse(200, "v1", TXT_ONE)
        fixture.responses += LiveSourceCatalogResponse(304)
        fixture.responses += LiveSourceCatalogResponse(200, "v2", TXT_TWO)
        val first = fixture.repository.refreshChannels(URL)
        assertTrue(first is LiveSourceRefreshResult.Updated)
        assertEquals(1, (first as LiveSourceRefreshResult.Updated).channels.size)

        fixture.now += 23 * 60 * 60_000L
        assertTrue(fixture.repository.refreshChannels(URL) is LiveSourceRefreshResult.Skipped)
        assertEquals(1, fixture.repository.loadCachedChannels(URL)!!.size)
        assertEquals(1, fixture.repository.loadCachedStatus(URL)!!.channelCount)

        fixture.now += 60 * 60_000L
        val notModified = fixture.repository.refreshChannels(URL)
        assertTrue(notModified is LiveSourceRefreshResult.Unchanged)

        // Manual refresh bypasses the window and still sends the ETag.
        val updated = fixture.repository.refreshChannels(URL, forceRefresh = true)
        assertTrue(updated is LiveSourceRefreshResult.Updated)
        assertEquals(2, (updated as LiveSourceRefreshResult.Updated).channels.size)
        assertEquals(listOf(null, "v1", "v1"), fixture.validators)
    }

    @Test
    fun failureKeepsCacheAndChangedUrlBypassesWindow() = runBlocking {
        val fixture = Fixture()
        fixture.responses += LiveSourceCatalogResponse(200, "v1", TXT_ONE)
        fixture.repository.refreshChannels(URL)
        fixture.now += LIVE_SOURCE_REFRESH_INTERVAL_MS
        fixture.responses += LiveSourceCatalogResponse(200, "bad", """{"revision":5,"sources":[]}""")
        assertThrows(IOException::class.java) {
            runBlocking { fixture.repository.refreshChannels(URL) }
        }
        assertEquals(1, fixture.repository.loadCachedChannels(URL)!!.size)

        fixture.responses += LiveSourceCatalogResponse(200, "other", TXT_TWO)
        val changed = fixture.repository.refreshChannels(OTHER_URL)
        assertTrue(changed is LiveSourceRefreshResult.Updated)
        assertEquals(2, fixture.repository.loadCachedChannels(OTHER_URL)!!.size)
        assertNull(fixture.repository.loadCachedChannels(URL))
    }

    @Test
    fun liveRepositoryUsesCachedChannelsWhenUpdateFeedFails() = runBlocking {
        val cached = decodeLiveSourceCatalog(TXT_ONE)
        val failing = object : LiveSourceCatalogRepository {
            override suspend fun loadCachedChannels(updateUrl: String): List<LiveChannel> = cached
            override suspend fun loadCachedStatus(updateUrl: String): LiveSourceCacheStatus? = null
            override suspend fun refreshChannels(
                updateUrl: String,
                forceRefresh: Boolean,
            ): LiveSourceRefreshResult = throw IOException("电视源解析失败")
        }
        val repository = DefaultLiveRepository(
            emptyList(),
            liveSourceCatalogRepository = failing,
        )
        assertEquals(listOf("CCTV-1"), repository.getCatalog(TvSourceSettings()).allChannels.map { it.name })
    }

    private class Fixture {
        var now = 1_700_000_000_000L
        var saved: CachedLiveSources? = null
        val responses = ArrayDeque<LiveSourceCatalogResponse>()
        val validators = mutableListOf<String?>()
        val repository = DefaultLiveSourceCatalogRepository(
            load = { saved },
            save = { saved = it },
            fetch = { _, etag ->
                validators += etag
                responses.removeFirst()
            },
            nowMs = { now },
        )
    }

    private companion object {
        const val URL = "https://example.test/live.txt"
        const val OTHER_URL = "https://example.test/other.txt"
        const val TXT_ONE = "央视,#genre#\nCCTV-1,https://example.test/cctv1\n"
        const val TXT_TWO = "央视,#genre#\nCCTV-1,https://example.test/cctv1\nCCTV-2,https://example.test/cctv2\n"
    }
}

package com.tvbox.app.data

import com.tvbox.app.domain.ApiLine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class VideoSourceCatalogRepositoryTest {
    private val first = source("first")
    private val second = source("second")

    @Test
    fun keepsCachedListAndSendsItsEtagOnlyOncePer24Hours() = runBlocking {
        val fixture = Fixture()
        fixture.responses += response(1, first, etag = "v1")
        fixture.responses += VideoSourceCatalogResponse(304)
        fixture.responses += response(2, second, etag = "v2")
        assertEquals(listOf(first), updatedSources(fixture.repository.refreshSources(URL)))
        // Within 24 hours: no network, cache is used.
        fixture.now += 23 * 60 * 60_000L
        assertTrue(fixture.repository.refreshSources(URL) is VideoSourceRefreshResult.Skipped)
        assertEquals(listOf(first), fixture.repository.loadCachedSources(URL))
        // After 24 hours: conditional request, 304 refreshes the check time.
        fixture.now += 60 * 60_000L
        val notModified = fixture.repository.refreshSources(URL)
        assertTrue(notModified is VideoSourceRefreshResult.Unchanged)
        assertEquals(1, (notModified as VideoSourceRefreshResult.Unchanged).sourceCount)
        assertEquals(listOf(first), fixture.repository.loadCachedSources(URL))
        fixture.now += 23 * 60 * 60_000L
        assertTrue(fixture.repository.refreshSources(URL) is VideoSourceRefreshResult.Skipped)
        fixture.now += 60 * 60_000L
        assertEquals(listOf(second), updatedSources(fixture.repository.refreshSources(URL)))
        assertEquals(listOf(null, "v1", "v1"), fixture.validators)
        assertEquals(listOf(URL, URL, URL), fixture.requestedUrls)
    }

    @Test
    fun sameRevisionWithChangedContentIsAccepted() = runBlocking {
        val fixture = Fixture()
        fixture.responses += response(5, first, etag = "v1")
        fixture.repository.refreshSources(URL)
        fixture.now += VIDEO_SOURCE_REFRESH_INTERVAL_MS
        // Hand-edited JSON may keep the same revision; content decides.
        fixture.responses += response(5, second, etag = "v2")
        assertEquals(listOf(second), updatedSources(fixture.repository.refreshSources(URL)))
        assertEquals(listOf(second), fixture.repository.loadCachedSources(URL))
    }

    @Test
    fun unchangedContentUpdatesCheckTimeAndEtag() = runBlocking {
        val fixture = Fixture()
        fixture.responses += response(5, first, etag = "v1")
        fixture.repository.refreshSources(URL)
        fixture.now += VIDEO_SOURCE_REFRESH_INTERVAL_MS
        fixture.responses += response(5, first, etag = "v1b")
        assertTrue(fixture.repository.refreshSources(URL) is VideoSourceRefreshResult.Unchanged)
        assertEquals("v1b", fixture.saved!!.etag)
        fixture.now += 60 * 60_000L
        assertTrue(fixture.repository.refreshSources(URL) is VideoSourceRefreshResult.Skipped)
        assertEquals(2, fixture.validators.size)
    }

    @Test
    fun changedUrlBypasses24HourWindowAndDoesNotSendOldEtag() = runBlocking {
        val fixture = Fixture()
        fixture.responses += response(5, first, etag = "v1")
        fixture.repository.refreshSources(URL)
        fixture.now += 60_000L
        fixture.responses += response(5, second, etag = "other")
        assertEquals(listOf(second), updatedSources(fixture.repository.refreshSources(OTHER_URL)))
        assertEquals(listOf(null, null), fixture.validators)
        assertEquals(listOf(second), fixture.repository.loadCachedSources(OTHER_URL))
        assertNull(fixture.repository.loadCachedSources(URL))
    }

    @Test
    fun invalidNetworkContentNeverReplacesCache() = runBlocking {
        val fixture = Fixture()
        fixture.responses += response(2, second, etag = "v2")
        fixture.repository.refreshSources(URL)
        fixture.now += VIDEO_SOURCE_REFRESH_INTERVAL_MS
        fixture.responses += VideoSourceCatalogResponse(200, "bad", "{\"revision\":0,\"sources\":[]}")
        assertTrue(runCatching { fixture.repository.refreshSources(URL) }.isFailure)
        assertEquals(listOf(second), fixture.repository.loadCachedSources(URL))
        assertEquals("v2", fixture.saved!!.etag)
        // Retry delay still applies after a failed attempt.
        assertTrue(fixture.repository.refreshSources(URL) is VideoSourceRefreshResult.Skipped)
        fixture.now += 16 * 60_000L
        fixture.responses += response(3, first, etag = "v3")
        assertEquals(listOf(first), updatedSources(fixture.repository.refreshSources(URL)))
    }

    @Test
    fun networkFailureKeepsCachedSourcesAndCanRetryLater() = runBlocking {
        val fixture = Fixture()
        fixture.responses += response(1, first, etag = "v1")
        fixture.repository.refreshSources(URL)
        fixture.now += VIDEO_SOURCE_REFRESH_INTERVAL_MS
        assertTrue(runCatching { fixture.repository.refreshSources(URL) }.exceptionOrNull() is IOException)
        assertEquals(listOf(first), fixture.repository.loadCachedSources(URL))
        fixture.now += 16 * 60_000L
        fixture.responses += response(2, second, etag = "v2")
        assertEquals(listOf(second), updatedSources(fixture.repository.refreshSources(URL)))
    }

    @Test
    fun rejectsInvalidLocalDataAndDoesNotSendItsEtag() = runBlocking {
        val fixture = Fixture()
        fixture.saved = CachedVideoSources("not json", "incorrect", fixture.now, URL)
        assertNull(fixture.repository.loadCachedSources(URL))
        fixture.responses += response(1, first, etag = "v1")
        assertEquals(listOf(first), updatedSources(fixture.repository.refreshSources(URL)))
        assertEquals(listOf<String?>(null), fixture.validators)
    }

    @Test
    fun forceRefreshBypasses24HourWindowAndRetryDelay() = runBlocking {
        val fixture = Fixture()
        fixture.responses += response(5, first, etag = "v1")
        fixture.repository.refreshSources(URL)
        // One minute later an automatic refresh is skipped, a manual one fetches.
        fixture.now += 60_000L
        assertTrue(fixture.repository.refreshSources(URL) is VideoSourceRefreshResult.Skipped)
        fixture.responses += response(5, second, etag = "v2")
        assertEquals(
            listOf(second),
            updatedSources(fixture.repository.refreshSources(URL, forceRefresh = true)),
        )
        assertEquals(listOf(null, "v1"), fixture.validators)
        // Manual refresh also bypasses the retry delay after a failure.
        fixture.responses += VideoSourceCatalogResponse(500)
        assertTrue(
            runCatching { fixture.repository.refreshSources(URL, forceRefresh = true) }.isFailure,
        )
        fixture.responses += response(5, first, etag = "v3")
        assertEquals(
            listOf(first),
            updatedSources(fixture.repository.refreshSources(URL, forceRefresh = true)),
        )
    }

    @Test
    fun forceRefresh304IsUnchangedAndUpdatesCheckTime() = runBlocking {
        val fixture = Fixture()
        fixture.responses += response(5, first, etag = "v1")
        fixture.repository.refreshSources(URL)
        fixture.now += 60_000L
        fixture.responses += VideoSourceCatalogResponse(304)
        val result = fixture.repository.refreshSources(URL, forceRefresh = true)
        assertTrue(result is VideoSourceRefreshResult.Unchanged)
        assertEquals(fixture.now, (result as VideoSourceRefreshResult.Unchanged).checkedAtMs)
        assertEquals(fixture.now, fixture.saved!!.checkedAtMs)
        assertEquals(
            VideoSourceCacheStatus(fixture.now, 1),
            fixture.repository.loadCachedStatus(URL),
        )
        assertNull(fixture.repository.loadCachedStatus(OTHER_URL))
    }

    @Test
    fun forceRefreshFailureKeepsCache() = runBlocking {
        val fixture = Fixture()
        fixture.responses += response(5, first, etag = "v1")
        fixture.repository.refreshSources(URL)
        fixture.now += 60_000L
        fixture.responses += VideoSourceCatalogResponse(200, "bad", "{\"revision\":0,\"sources\":[]}")
        assertTrue(
            runCatching { fixture.repository.refreshSources(URL, forceRefresh = true) }.isFailure,
        )
        assertEquals(listOf(first), fixture.repository.loadCachedSources(URL))
        assertEquals("v1", fixture.saved!!.etag)
    }

    @Test
    fun rejectsDuplicateAndInvalidSources() {
        assertTrue(runCatching {
            decodeVideoSourceCatalog(Json.encodeToString(VideoSourceCatalog(1, listOf(first, first))))
        }.isFailure)
        assertTrue(runCatching {
            decodeVideoSourceCatalog(Json.encodeToString(VideoSourceCatalog(1, listOf(source("custom_example")))))
        }.isFailure)
        assertTrue(runCatching {
            decodeVideoSourceCatalog(Json.encodeToString(VideoSourceCatalog(1, listOf(
                first.copy(baseUrls = listOf("https://example.test/?value=1")),
            ))))
        }.isFailure)
        assertTrue(runCatching {
            decodeVideoSourceCatalog(Json.encodeToString(VideoSourceCatalog(0, listOf(first))))
        }.isFailure)
    }

    private fun updatedSources(result: VideoSourceRefreshResult): List<ApiLine> =
        (result as VideoSourceRefreshResult.Updated).sources

    private fun response(revision: Long, source: ApiLine, etag: String): VideoSourceCatalogResponse {
        val body = Json.encodeToString(VideoSourceCatalog(revision, listOf(source)))
        return VideoSourceCatalogResponse(200, etag, body)
    }

    private class Fixture {
        var now = 1_700_000_000_000L
        var saved: CachedVideoSources? = null
        val validators = mutableListOf<String?>()
        val requestedUrls = mutableListOf<String>()
        val responses = ArrayDeque<VideoSourceCatalogResponse>()
        val repository = DefaultVideoSourceCatalogRepository(
            load = { saved },
            save = { saved = it },
            fetch = { url, etag ->
                requestedUrls += url
                validators += etag
                responses.removeFirstOrNull() ?: throw IOException("Controlled network failure")
            },
            nowMs = { now },
        )
    }

    private companion object {
        const val URL = "https://sources.example.test/movies.json"
        const val OTHER_URL = "https://other.example.test/movies.json"
        fun source(id: String) = ApiLine(id, id, listOf("https://$id.example.test/api/"))
    }
}

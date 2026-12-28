package com.tvbox.app.data

import android.content.Context
import com.tvbox.app.domain.ApiLine
import com.tvbox.app.domain.DEFAULT_VIDEO_SOURCE_UPDATE_URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MAX_RESPONSE_BYTES = 128 * 1024L
private const val RETRY_DELAY_MS = 15 * 60_000L
internal const val VIDEO_SOURCE_REFRESH_INTERVAL_MS = 24 * 60 * 60_000L
private val catalogJson = Json { ignoreUnknownKeys = true }
private val sourceIdPattern = Regex("[a-z0-9_-]{1,48}")

@Serializable
internal data class VideoSourceCatalog(val revision: Long, val sources: List<ApiLine>)

internal fun decodeVideoSourceCatalog(raw: String): VideoSourceCatalog {
    require(raw.length <= MAX_RESPONSE_BYTES)
    val catalog = catalogJson.decodeFromString<VideoSourceCatalog>(raw.trimStart('\uFEFF'))
    require(catalog.revision > 0 && catalog.sources.size in 1..100)
    require(catalog.sources.map { it.id }.distinct().size == catalog.sources.size)
    require(catalog.sources.all { source ->
        sourceIdPattern.matches(source.id) && !source.id.startsWith("custom_") &&
            source.name.isNotBlank() && source.name.length <= 60 && source.name.none(Char::isISOControl) &&
            source.baseUrls.size in 1..4 && source.baseUrls.all { rawUrl ->
                val url = rawUrl.toHttpUrlOrNull()
                rawUrl.length <= 512 && url != null && url.isHttps && url.username.isEmpty() &&
                    url.encodedPassword.isEmpty() && url.query == null && url.fragment == null && rawUrl.endsWith("/")
            }
    })
    return catalog
}

@Serializable
internal data class CachedVideoSources(
    val json: String,
    val etag: String?,
    val checkedAtMs: Long,
    val url: String,
)

internal data class VideoSourceCatalogResponse(
    val status: Int,
    val etag: String? = null,
    val body: String? = null,
)

/** Outcome of a video source refresh, so the UI can report what actually happened. */
sealed interface VideoSourceRefreshResult {
    /** A new list was fetched and cached; [sources] should replace the active list. */
    data class Updated(val sources: List<ApiLine>, val checkedAtMs: Long) : VideoSourceRefreshResult

    /** The server list is unchanged (304 or identical content); cache check time was refreshed. */
    data class Unchanged(val checkedAtMs: Long, val sourceCount: Int) : VideoSourceRefreshResult

    /** No network check was made (inside the 24-hour window or the retry delay). */
    data class Skipped(val checkedAtMs: Long?, val sourceCount: Int?) : VideoSourceRefreshResult
}

/** Persisted cache status for display: when the list was last checked and how many sources it has. */
data class VideoSourceCacheStatus(val checkedAtMs: Long, val sourceCount: Int)

interface VideoSourceCatalogRepository {
    suspend fun loadCachedSources(updateUrl: String = DEFAULT_VIDEO_SOURCE_UPDATE_URL): List<ApiLine>?
    suspend fun loadCachedStatus(updateUrl: String = DEFAULT_VIDEO_SOURCE_UPDATE_URL): VideoSourceCacheStatus?

    /**
     * Refresh the default source list from [updateUrl]. Automatic refreshes are limited to one
     * successful check per 24 hours; [forceRefresh] (manual update) bypasses that window and the
     * retry delay but still sends the cached ETag. Failures throw and leave the cache intact.
     */
    suspend fun refreshSources(
        updateUrl: String = DEFAULT_VIDEO_SOURCE_UPDATE_URL,
        forceRefresh: Boolean = false,
    ): VideoSourceRefreshResult
}

internal class DefaultVideoSourceCatalogRepository(
    private val load: () -> CachedVideoSources?,
    private val save: (CachedVideoSources) -> Unit,
    private val fetch: (url: String, etag: String?) -> VideoSourceCatalogResponse,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : VideoSourceCatalogRepository {
    private val mutex = Mutex()
    private var lastAttemptMs: Long? = null
    private var lastAttemptUrl: String? = null

    override suspend fun loadCachedSources(updateUrl: String): List<ApiLine>? = withContext(Dispatchers.IO) {
        readCached()?.takeIf { it.first.url == updateUrl }?.second?.sources
    }

    override suspend fun loadCachedStatus(updateUrl: String): VideoSourceCacheStatus? =
        withContext(Dispatchers.IO) {
            readCached()?.takeIf { it.first.url == updateUrl }?.let { (record, catalog) ->
                VideoSourceCacheStatus(record.checkedAtMs, catalog.sources.size)
            }
        }

    override suspend fun refreshSources(
        updateUrl: String,
        forceRefresh: Boolean,
    ): VideoSourceRefreshResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val cached = readCached()
            val sameUrlCache = cached?.takeIf { it.first.url == updateUrl }
            val now = nowMs()
            if (!forceRefresh) {
                // Checked successfully within the last 24 hours for this URL: keep using the cache.
                if (sameUrlCache != null &&
                    now - sameUrlCache.first.checkedAtMs in 0 until VIDEO_SOURCE_REFRESH_INTERVAL_MS
                ) {
                    return@withLock VideoSourceRefreshResult.Skipped(
                        sameUrlCache.first.checkedAtMs,
                        sameUrlCache.second.sources.size,
                    )
                }
                // A changed URL bypasses both the 24-hour window and the retry delay.
                if (lastAttemptUrl == updateUrl &&
                    lastAttemptMs?.let { now - it in 0 until RETRY_DELAY_MS } == true
                ) {
                    return@withLock VideoSourceRefreshResult.Skipped(
                        sameUrlCache?.first?.checkedAtMs,
                        sameUrlCache?.second?.sources?.size,
                    )
                }
            }
            lastAttemptMs = now
            lastAttemptUrl = updateUrl

            val result = fetch(updateUrl, sameUrlCache?.first?.etag)
            if (result.status == 304) {
                val record = sameUrlCache?.first ?: throw IOException("304 without a cached local list")
                save(record.copy(checkedAtMs = now))
                return@withLock VideoSourceRefreshResult.Unchanged(
                    now,
                    checkNotNull(sameUrlCache).second.sources.size,
                )
            }
            val body = result.body?.takeIf { result.status == 200 }
                ?: throw IOException("Video source catalog HTTP ${result.status}")
            val catalog = decodeVideoSourceCatalog(body)
            val previous = sameUrlCache?.second
            // Content equality decides change; revision only has to be positive, so a
            // hand-edited JSON that keeps the same revision is still accepted.
            if (catalog == previous) {
                save(checkNotNull(sameUrlCache).first.copy(etag = result.etag, checkedAtMs = now))
                return@withLock VideoSourceRefreshResult.Unchanged(now, catalog.sources.size)
            }
            save(CachedVideoSources(body, result.etag, now, updateUrl))
            if (catalog.sources == previous?.sources) {
                VideoSourceRefreshResult.Unchanged(now, catalog.sources.size)
            } else {
                VideoSourceRefreshResult.Updated(catalog.sources, now)
            }
        }
    }

    private fun readCached(): Pair<CachedVideoSources, VideoSourceCatalog>? {
        val record = runCatching(load).getOrNull() ?: return null
        val catalog = runCatching { decodeVideoSourceCatalog(record.json) }.getOrNull() ?: return null
        return record to catalog
    }
}

internal fun videoSourceCatalogRepository(context: Context): VideoSourceCatalogRepository {
    val preferences = context.applicationContext.getSharedPreferences("video_source_catalog", Context.MODE_PRIVATE)
    val client = OkHttpClient.Builder()
        .callTimeout(6, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()
    return DefaultVideoSourceCatalogRepository(
        load = { preferences.getString("snapshot", null)?.let { catalogJson.decodeFromString<CachedVideoSources>(it) } },
        save = { check(preferences.edit().putString("snapshot", catalogJson.encodeToString(it)).commit()) },
        fetch = { url, etag ->
            val request = Request.Builder().url(url).header("Cache-Control", "no-cache").apply {
                if (etag != null) header("If-None-Match", etag)
            }.build()
            client.newCall(request).execute().use { response ->
                val body = if (response.code == 200) {
                    val stream = response.body.source()
                    if (stream.request(MAX_RESPONSE_BYTES + 1)) throw IOException("Video source catalog too large")
                    stream.readUtf8()
                } else null
                VideoSourceCatalogResponse(response.code, response.header("ETag"), body)
            }
        },
    )
}

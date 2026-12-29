package com.tvbox.app.data

import android.content.Context
import com.tvbox.app.domain.DEFAULT_LIVE_SOURCE_UPDATE_URL
import com.tvbox.app.domain.LiveChannel
import com.tvbox.app.domain.parseCustomTvChannels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MAX_LIVE_RESPONSE_BYTES = 2 * 1024 * 1024L
private const val LIVE_RETRY_DELAY_MS = 15 * 60_000L
internal const val LIVE_SOURCE_REFRESH_INTERVAL_MS = 24 * 60 * 60_000L
private val liveCatalogJson = Json { ignoreUnknownKeys = true }

/** Parse a live channel list (m3u or txt); anything else is a parse failure, never a crash. */
internal fun decodeLiveSourceCatalog(raw: String): List<LiveChannel> {
    require(raw.length <= MAX_LIVE_RESPONSE_BYTES) { "电视源清单过大" }
    return try {
        parseCustomTvChannels(raw)
    } catch (error: IOException) {
        throw IOException("电视源解析失败：${error.message}")
    }
}

@Serializable
internal data class CachedLiveSources(
    val text: String,
    val etag: String?,
    val checkedAtMs: Long,
    val url: String,
)

internal data class LiveSourceCatalogResponse(
    val status: Int,
    val etag: String? = null,
    val body: String? = null,
)

/** Outcome of a live source refresh, mirroring the video source refresh results. */
sealed interface LiveSourceRefreshResult {
    data class Updated(val channels: List<LiveChannel>, val checkedAtMs: Long) : LiveSourceRefreshResult
    data class Unchanged(val checkedAtMs: Long, val channelCount: Int) : LiveSourceRefreshResult
    data class Skipped(val checkedAtMs: Long?, val channelCount: Int?) : LiveSourceRefreshResult
}

data class LiveSourceCacheStatus(val checkedAtMs: Long, val channelCount: Int)

interface LiveSourceCatalogRepository {
    suspend fun loadCachedChannels(updateUrl: String = DEFAULT_LIVE_SOURCE_UPDATE_URL): List<LiveChannel>?
    suspend fun loadCachedStatus(updateUrl: String = DEFAULT_LIVE_SOURCE_UPDATE_URL): LiveSourceCacheStatus?

    /**
     * Refresh the default live channel list from [updateUrl]. Automatic refreshes are limited to
     * one successful check per 24 hours; [forceRefresh] bypasses that window and the retry delay
     * but still sends the cached ETag. Failures throw and leave the cache intact.
     */
    suspend fun refreshChannels(
        updateUrl: String = DEFAULT_LIVE_SOURCE_UPDATE_URL,
        forceRefresh: Boolean = false,
    ): LiveSourceRefreshResult
}

internal class DefaultLiveSourceCatalogRepository(
    private val load: () -> CachedLiveSources?,
    private val save: (CachedLiveSources) -> Unit,
    private val fetch: (url: String, etag: String?) -> LiveSourceCatalogResponse,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : LiveSourceCatalogRepository {
    private val mutex = Mutex()
    private var lastAttemptMs: Long? = null
    private var lastAttemptUrl: String? = null

    override suspend fun loadCachedChannels(updateUrl: String): List<LiveChannel>? =
        withContext(Dispatchers.IO) {
            readCached()?.takeIf { it.first.url == updateUrl }?.second
        }

    override suspend fun loadCachedStatus(updateUrl: String): LiveSourceCacheStatus? =
        withContext(Dispatchers.IO) {
            readCached()?.takeIf { it.first.url == updateUrl }?.let { (record, channels) ->
                LiveSourceCacheStatus(record.checkedAtMs, channels.size)
            }
        }

    override suspend fun refreshChannels(
        updateUrl: String,
        forceRefresh: Boolean,
    ): LiveSourceRefreshResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val cached = readCached()
            val sameUrlCache = cached?.takeIf { it.first.url == updateUrl }
            val now = nowMs()
            if (!forceRefresh) {
                if (sameUrlCache != null &&
                    now - sameUrlCache.first.checkedAtMs in 0 until LIVE_SOURCE_REFRESH_INTERVAL_MS
                ) {
                    return@withLock LiveSourceRefreshResult.Skipped(
                        sameUrlCache.first.checkedAtMs,
                        sameUrlCache.second.size,
                    )
                }
                if (lastAttemptUrl == updateUrl &&
                    lastAttemptMs?.let { now - it in 0 until LIVE_RETRY_DELAY_MS } == true
                ) {
                    return@withLock LiveSourceRefreshResult.Skipped(
                        sameUrlCache?.first?.checkedAtMs,
                        sameUrlCache?.second?.size,
                    )
                }
            }
            lastAttemptMs = now
            lastAttemptUrl = updateUrl

            val result = fetch(updateUrl, sameUrlCache?.first?.etag)
            if (result.status == 304) {
                val record = sameUrlCache?.first ?: throw IOException("304 without a cached local list")
                save(record.copy(checkedAtMs = now))
                return@withLock LiveSourceRefreshResult.Unchanged(
                    now,
                    checkNotNull(sameUrlCache).second.size,
                )
            }
            val body = result.body?.takeIf { result.status == 200 }
                ?: throw IOException("Live source catalog HTTP ${result.status}")
            val channels = decodeLiveSourceCatalog(body)
            val previous = sameUrlCache?.second
            if (body == sameUrlCache?.first?.text || channels == previous) {
                save(checkNotNull(sameUrlCache).first.copy(etag = result.etag, checkedAtMs = now))
                return@withLock LiveSourceRefreshResult.Unchanged(now, channels.size)
            }
            save(CachedLiveSources(body, result.etag, now, updateUrl))
            LiveSourceRefreshResult.Updated(channels, now)
        }
    }

    private fun readCached(): Pair<CachedLiveSources, List<LiveChannel>>? {
        val record = runCatching(load).getOrNull() ?: return null
        val channels = runCatching { decodeLiveSourceCatalog(record.text) }.getOrNull() ?: return null
        return record to channels
    }
}

internal fun liveSourceCatalogRepository(context: Context): LiveSourceCatalogRepository {
    val preferences = context.applicationContext.getSharedPreferences("live_source_catalog", Context.MODE_PRIVATE)
    val client = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    return DefaultLiveSourceCatalogRepository(
        load = { preferences.getString("snapshot", null)?.let { liveCatalogJson.decodeFromString<CachedLiveSources>(it) } },
        save = { check(preferences.edit().putString("snapshot", liveCatalogJson.encodeToString(it)).commit()) },
        fetch = { url, etag ->
            val request = Request.Builder().url(url).header("Cache-Control", "no-cache").apply {
                if (etag != null) header("If-None-Match", etag)
            }.build()
            client.newCall(request).execute().use { response ->
                val body = if (response.code == 200) {
                    val stream = response.body.source()
                    if (stream.request(MAX_LIVE_RESPONSE_BYTES + 1)) throw IOException("电视源清单过大")
                    stream.readUtf8()
                } else null
                LiveSourceCatalogResponse(response.code, response.header("ETag"), body)
            }
        },
    )
}

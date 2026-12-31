package com.tvbox.app.domain

import java.io.IOException

/**
 * Mirror hosts for the update manifest, tried in order when the primary
 * (raw.githubusercontent.com) fetch fails. Some TV networks reset
 * connections to the raw domain while jsDelivr stays reachable.
 *
 * jsDelivr serves the repo file through its CDN cache (@main can lag the
 * branch by up to ~12 hours), so mirrors are fallback-only: the primary
 * stays authoritative and a just-published release may appear on mirrors
 * later, never earlier.
 */
private val MANIFEST_MIRROR_HOSTS = listOf("cdn.jsdelivr.net", "fastly.jsdelivr.net")

/**
 * Ordered manifest URLs to try: [primaryUrl] first, then jsDelivr mirrors
 * for the same manifest file. The file name comes from the primary URL path
 * so the TV flavor keeps reading update.json and mobile update-mobile.json.
 */
fun appUpdateManifestUrls(primaryUrl: String): List<String> {
    val fileName = primaryUrl.substringBefore('?').substringBefore('#')
        .trimEnd('/').substringAfterLast('/')
        .takeIf { it.isNotBlank() } ?: "update.json"
    val mirrors = MANIFEST_MIRROR_HOSTS.map { host ->
        "https://$host/gh/alanxie1999/tvbox@main/$fileName"
    }
    return (listOf(primaryUrl) + mirrors).distinct()
}

/**
 * Runs [fetch] against each URL in order and returns the first success.
 * [onFailure] observes each failed attempt (for logging). When every URL
 * fails, throws an [IOException] whose message is user-friendly Chinese;
 * the last raw failure is kept as the cause for logs.
 */
fun <T> fetchAppUpdateManifestWithFallback(
    urls: List<String>,
    onFailure: (url: String, error: Throwable) -> Unit = { _, _ -> },
    fetch: (url: String) -> T,
): T {
    var lastError: Throwable? = null
    for (url in urls) {
        try {
            return fetch(url)
        } catch (error: Throwable) {
            if (error is InterruptedException) throw error
            lastError = error
            onFailure(url, error)
        }
    }
    throw IOException(appUpdateCheckFailureMessage(lastError), lastError)
}

/** Friendly Chinese message for an update-check failure; never raw SSL text. */
fun appUpdateCheckFailureMessage(error: Throwable?): String =
    "检查更新失败：${networkFailureReason(error)}，请稍后重试"

/** Friendly Chinese message for an update-download failure. */
fun appUpdateDownloadFailureMessage(error: Throwable?): String {
    val message = error?.message?.trim().orEmpty()
    // Already-friendly messages from the download path pass through.
    if (message.any { it in '\u4e00'..'\u9fff' }) return message
    return "更新下载失败：${networkFailureReason(error)}，请稍后重试"
}

private fun networkFailureReason(error: Throwable?): String {
    val text = generateSequence(error) { it.cause }
        .mapNotNull { it.message }
        .joinToString(" ")
        .lowercase()
    return when {
        "reset" in text || "ssl" in text || "handshake" in text -> "网络连接被重置"
        "timeout" in text || "timed out" in text -> "网络连接超时"
        "unknownhost" in text || "unable to resolve" in text -> "无法解析更新服务器地址"
        "更新检查失败：" in (error?.message ?: "") ->
            "更新服务器返回异常（${error?.message?.substringAfterLast('：')}）"
        else -> "网络连接失败"
    }
}

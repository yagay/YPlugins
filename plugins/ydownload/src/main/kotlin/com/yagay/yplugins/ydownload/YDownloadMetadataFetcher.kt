package com.yagay.yplugins.ydownload

import com.yagay.yplugins.ydownload.api.YDownloadMetadata
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

class YDownloadMetadataFetcher(
    private val client: OkHttpClient,
) {
    suspend fun fetch(
        url: String,
        referer: String?,
        userAgent: String?,
        cookies: String?,
        username: String?,
        password: String?,
        customHeaders: Map<String, String> = emptyMap(),
    ): Result<YDownloadMetadata> =
        withContext(Dispatchers.IO) {
            runCatching {
                val head = Request.Builder()
                    .url(url)
                    .head()
                    .applyHeaders(
                        referer,
                        userAgent,
                        cookies,
                        username,
                        password,
                        customHeaders,
                    )
                    .build()

                client.newScopedCall(head).execute().use { response ->
                    if (response.isSuccessful) {
                        return@runCatching response.toMetadata(url)
                    }
                }

                val range = Request.Builder()
                    .url(url)
                    .get()
                    .header("Range", "bytes=0-0")
                    .applyHeaders(
                        referer,
                        userAgent,
                        cookies,
                        username,
                        password,
                        customHeaders,
                    )
                    .build()

                client.newScopedCall(range).execute().use { response ->
                    if (!response.isSuccessful) {
                        error("HTTP " + response.code)
                    }
                    response.toMetadata(url)
                }
            }
        }

    private fun okhttp3.Response.toMetadata(
        url: String,
    ): YDownloadMetadata {
        val contentRange = header("Content-Range")
        val totalFromRange =
            contentRange
                ?.substringAfterLast('/')
                ?.toLongOrNull()
        val total =
            totalFromRange
                ?: body?.contentLength()
                    ?.takeIf { it >= 0L }
                ?: -1L
        val contentDisposition =
            header("Content-Disposition")
        val fileName =
            fileNameFromDisposition(contentDisposition)
                ?: url.substringBefore('?')
                    .substringAfterLast('/')
                    .takeIf { it.isNotBlank() }
                ?: "download"
        val mime =
            header("Content-Type")
                ?.substringBefore(';')
                ?.trim()
                .orEmpty()
        val supportsRanges =
            code == 206 ||
                header("Accept-Ranges")
                    ?.equals("bytes", ignoreCase = true) == true

        return YDownloadMetadata(
            fileName = sanitizeFileName(fileName),
            mimeType = mime,
            totalBytes = total,
            supportsRanges = supportsRanges,
        )
    }

    private fun fileNameFromDisposition(
        value: String?,
    ): String? {
        if (value.isNullOrBlank()) return null

        val utf8 =
            Regex(
                """filename\*=UTF-8''([^;]+)""",
                RegexOption.IGNORE_CASE,
            ).find(value)
                ?.groupValues
                ?.getOrNull(1)
        if (!utf8.isNullOrBlank()) {
            return runCatching {
                URLDecoder.decode(
                    utf8,
                    StandardCharsets.UTF_8.name(),
                )
            }.getOrDefault(utf8)
        }

        return Regex(
            """filename="?([^";]+)"?""",
            RegexOption.IGNORE_CASE,
        ).find(value)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
    }

    companion object {
        fun sanitizeFileName(value: String): String =
            value
                .replace(
                    Regex("""[\\/:*?"<>|]"""),
                    "_",
                )
                .trim()
                .ifBlank { "download" }
    }
}

internal fun Request.Builder.applyHeaders(
    referer: String?,
    userAgent: String?,
    cookies: String?,
    username: String?,
    password: String?,
    customHeaders: Map<String, String> = emptyMap(),
): Request.Builder {
    if (!referer.isNullOrBlank() || !cookies.isNullOrBlank() || !username.isNullOrBlank() || customHeaders.isNotEmpty()) {
        tag(OriginBoundRequest::class.java, OriginBoundRequest)
    }
    customHeaders.forEach { (name, value) ->
        if (
            name.isNotBlank() &&
            value.isNotBlank()
        ) {
            header(name.trim(), value.trim())
        }
    }
    referer
        ?.takeIf { it.isNotBlank() }
        ?.let { header("Referer", it) }
    userAgent
        ?.takeIf { it.isNotBlank() }
        ?.let { header("User-Agent", it) }
    cookies
        ?.takeIf { it.isNotBlank() }
        ?.let { header("Cookie", it) }

    if (
        !username.isNullOrBlank() &&
        password != null
    ) {
        header(
            "Authorization",
            okhttp3.Credentials.basic(username, password),
        )
    }

    return this
}


private object OriginBoundRequest

internal fun OkHttpClient.newScopedCall(request: Request): okhttp3.Call {
    if (request.tag(OriginBoundRequest::class.java) == null) return newCall(request)
    check(request.url.isHttps) { "HTTPS required for origin-bound request headers" }
    return newBuilder().followRedirects(false).followSslRedirects(false).build().newCall(request)
}

internal fun validRequestHeaderValue(value: String): Boolean =
    value.length <= 16_384 && value.all { it == '\t' || it.code in 0x20..0x7e }

private val reservedRequestHeaders = setOf(
    "accept-encoding", "authorization", "connection", "content-length", "cookie", "expect",
    "host", "if-match", "if-modified-since", "if-none-match", "if-range", "if-unmodified-since",
    "keep-alive", "proxy-authorization", "proxy-connection", "range", "referer", "te", "trailer",
    "transfer-encoding", "upgrade", "user-agent",
)
private val requestHeaderName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

internal fun parseRequestHeaders(text: String): Map<String, String> {
    require(text.length <= 32_768)
    val parsed = linkedMapOf<String, String>()
    val seen = hashSetOf<String>()
    for (line in text.lineSequence()) {
        if (line.isBlank()) continue
        val separator = line.indexOf(':')
        require(separator > 0 && parsed.size < 32)
        val name = line.substring(0, separator).trim()
        val value = line.substring(separator + 1).trim()
        val key = name.lowercase(java.util.Locale.ROOT)
        require(name.length <= 128 && requestHeaderName.matches(name) && key !in reservedRequestHeaders && seen.add(key))
        require(value.isNotEmpty() && validRequestHeaderValue(value))
        parsed[name] = value
    }
    return parsed
}


internal data class DownloadRequestHeaders(
    val referer: String?,
    val userAgent: String?,
    val cookies: String?,
    val username: String?,
    val password: String?,
    val custom: Map<String,String>,
)

internal fun validateDownloadRequestHeaders(
    url: String,
    backend: com.yagay.yplugins.ydownload.api.YDownloadBackend,
    headers: DownloadRequestHeaders,
): DownloadRequestHeaders {
    val address = requireNotNull(url.toHttpUrlOrNull())
    require(address.username.isEmpty() && address.password.isEmpty())
    with(headers) {
        require((username == null) == (password == null) && username?.contains(':') != true)
        require(listOfNotNull(referer,userAgent,cookies,username,password).all(::validRequestHeaderValue))
        if (referer != null) require(referer.toHttpUrlOrNull()?.let { it.username.isEmpty() && it.password.isEmpty() } == true)
        if (referer != null || cookies != null || username != null || custom.isNotEmpty()) {
            require(address.isHttps && backend == com.yagay.yplugins.ydownload.api.YDownloadBackend.Private)
        }
    }
    return headers
}

internal fun com.yagay.yplugins.ydownload.api.YDownloadItem.canEditRequest(): Boolean =
    downloadedBytes == 0L && chunks.isEmpty() && outputUri == null && systemId == null &&
        (state == com.yagay.yplugins.ydownload.api.YDownloadState.Pending ||
         state == com.yagay.yplugins.ydownload.api.YDownloadState.Scheduled ||
         state == com.yagay.yplugins.ydownload.api.YDownloadState.Paused ||
         state == com.yagay.yplugins.ydownload.api.YDownloadState.Failed)

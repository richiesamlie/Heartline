// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.update

import com.heartline.shared.AppInfo
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Reads the project's releases from the GitHub API and downloads release files. No personal data is sent. */
open class GitHubReleaseClient(
    private val userAgent: String,
    private val allowLocalhostForTesting: Boolean = false,
    private val progressThrottleMs: Long = 0L,
    private val log: (String) -> Unit = {},
    private val maxDownloadBytes: Long = MAX_DOWNLOAD_BYTES,
    private val releasesApiUrl: String = RELEASES_API,
    private val releasesAtomUrl: String = RELEASES_ATOM,
    private val releaseDownloadBaseUrl: String = RELEASE_DOWNLOAD_BASE
) {
    class HttpStatusException(val code: Int, val url: String, val rateLimited: Boolean = false) : IOException("HTTP $code for $url")

    private val cacheLock = Any()
    private var cachedEtag: String? = null
    private var cachedReleases: List<Release>? = null

    open suspend fun releases(): List<Release> = try {
        fetchApiReleases()
    } catch (e: HttpStatusException) {
        if (e.code == HttpURLConnection.HTTP_FORBIDDEN || e.code == TOO_MANY_REQUESTS) {
            log("GitHub releases API returned HTTP ${e.code}; falling back to Atom feed")
            fetchAtomReleases(e)
        } else {
            throw e
        }
    }

    private suspend fun fetchApiReleases(): List<Release> {
        val (etag, cached) = synchronized(cacheLock) { cachedEtag to cachedReleases }
        val (notModified, body, newEtag) = withContext(Dispatchers.IO) {
            val connection = open(releasesApiUrl, ifNoneMatch = if (cached != null) etag else null)
            try {
                if (connection.responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    Triple(true, "", null)
                } else {
                    val text = connection.inputStream.bufferedReader().use { it.readText() }
                    val nextTag = connection.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                    Triple(false, text, nextTag)
                }
            } finally {
                connection.disconnect()
            }
        }
        if (notModified && cached != null) return cached
        val parsed = Releases.parse(body)
        synchronized(cacheLock) {
            cachedEtag = newEtag
            cachedReleases = parsed
        }
        return parsed
    }

    private suspend fun fetchAtomReleases(apiError: HttpStatusException): List<Release> {
        val xml = try {
            fetchText(releasesAtomUrl, accept = "application/atom+xml, application/xml;q=0.9")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw IOException("GitHub API rate limit (HTTP ${apiError.code}); fallback failed: ${e.message}", e)
        }
        val entries = Releases.parseAtom(xml)
        if (entries.isEmpty()) {
            throw IOException("GitHub API rate limit (HTTP ${apiError.code}); release feed was empty", apiError)
        }
        val attemptsByChannel = mutableMapOf<AppVersion.Channel, Int>()
        val satisfiedChannels = mutableSetOf<AppVersion.Channel>()
        val base = releaseDownloadBaseUrl.trimEnd('/')
        return entries.mapNotNull { entry ->
            val channel = AppVersion.parse(entry.tag)?.channel
            val attempts = if (channel != null) attemptsByChannel[channel] ?: 0 else 0
            val shouldFetchSums = channel != null &&
                channel !in satisfiedChannels &&
                attempts < MAX_FALLBACK_SUMS_PER_CHANNEL
            val sumsText = if (shouldFetchSums) {
                attemptsByChannel[channel] = attempts + 1
                runCatching {
                    fetchText("$base/${entry.tag}/${Releases.CHECKSUMS}", accept = "text/plain, */*")
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                }.getOrNull()
            } else {
                null
            }
            val release = Releases.fromAtomEntry(entry, sumsText, releaseDownloadBaseUrl)
            if (channel != null && release != null && release.phoneApk != null && release.watchApk != null) {
                satisfiedChannels += channel
            }
            release
        }
    }

    open suspend fun text(url: String): String = fetchText(url, accept = "application/vnd.github+json")

    private suspend fun fetchText(url: String, accept: String): String = withContext(Dispatchers.IO) {
        open(url, accept = accept).run {
            try {
                inputStream.bufferedReader().use { it.readText() }
            } finally {
                disconnect()
            }
        }
    }

    /**
     * Downloads [url] into [target], continuing a partial [target] from where it stopped (an HTTP
     * `Range` request), and returns the whole file's SHA-256 (lowercase hex). [onProgress] gets
     * the bytes on disk and the total (0 when unknown).
     */
    open suspend fun download(url: String, target: File, onProgress: (Long, Long) -> Unit = { _, _ -> }): String =
        withContext(Dispatchers.IO) {
            target.parentFile?.mkdirs()
            val have = if (target.isFile) target.length() else 0L
            if (have > maxDownloadBytes) {
                target.delete()
                throw IOException("Partial download exceeds maximum size ($maxDownloadBytes B)")
            }
            val connection = open(url, accept = "application/octet-stream", from = have)
            try {
                val code = connection.responseCode
                val contentRange = connection.getHeaderField("Content-Range")
                val append = code == HttpURLConnection.HTTP_PARTIAL
                if (append) {
                    val rangeStart = rangeStartOf(contentRange)
                    if (have <= 0L || rangeStart == null || rangeStart != have) {
                        throw IOException("Unexpected HTTP 206 Content-Range '$contentRange' for offset $have")
                    }
                }
                val length = connection.contentLengthLong
                val total = when {
                    code == RANGE_NOT_SATISFIABLE -> have
                    append -> totalOf(contentRange) ?: if (length > 0) have + length else 0L
                    else -> length.coerceAtLeast(0L)
                }
                if (total > maxDownloadBytes) {
                    throw IOException("Update size $total B exceeds maximum $maxDownloadBytes B")
                }
                val mode = when {
                    append -> "resuming"
                    code == RANGE_NOT_SATISFIABLE -> "complete"
                    else -> "from the start"
                }
                log("download ${target.name}: had $have bytes, HTTP $code, $mode, total $total")
                if (code != RANGE_NOT_SATISFIABLE) {
                    var exceededCap = false
                    try {
                        connection.inputStream.use { input ->
                            FileOutputStream(target, append).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                var done = if (append) have else 0L
                                var lastReportedAt = if (progressThrottleMs > 0L) Long.MIN_VALUE else 0L
                                onProgress(done, total)
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    if (done + n > maxDownloadBytes) {
                                        exceededCap = true
                                        throw IOException("Download exceeded maximum size ($maxDownloadBytes B)")
                                    }
                                    output.write(buffer, 0, n)
                                    done += n
                                    if (progressThrottleMs <= 0L) {
                                        onProgress(done, total)
                                    } else {
                                        val now = System.nanoTime() / 1_000_000L
                                        val due = lastReportedAt == Long.MIN_VALUE ||
                                            now - lastReportedAt >= progressThrottleMs ||
                                            (total > 0 && done >= total)
                                        if (due) {
                                            lastReportedAt = now
                                            onProgress(done, total)
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        if (exceededCap) target.delete()
                    }
                }
            } finally {
                connection.disconnect()
            }
            sha256(target)
        }

    private fun parseUrl(raw: String, base: URL? = null): URL = try {
        val uri = if (base == null) URI(raw) else base.toURI().resolve(raw)
        uri.toURL()
    } catch (e: URISyntaxException) {
        throw IOException("Invalid URL: $raw", e)
    } catch (e: IllegalArgumentException) {
        throw IOException("Invalid URL: $raw", e)
    }

    private fun open(
        url: String,
        accept: String = "application/vnd.github+json",
        from: Long = 0,
        ifNoneMatch: String? = null
    ): HttpURLConnection {
        var current = url
        var etagHeader = ifNoneMatch
        repeat(MAX_REDIRECTS + 1) {
            val parsed = parseUrl(current)
            if (!isAllowedUpdateUrl(parsed)) throw IOException("Refusing non-GitHub or non-HTTPS URL: $current")
            val connection = parsed.openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", accept)
            connection.setRequestProperty("User-Agent", userAgent)
            if (etagHeader != null) connection.setRequestProperty("If-None-Match", etagHeader)
            if (from > 0) connection.setRequestProperty("Range", "bytes=$from-")
            val code = connection.responseCode
            if (code in REDIRECT_CODES) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirect without Location header for $current")
                current = parseUrl(location, parsed).toString()
                etagHeader = null
                return@repeat
            }
            if (code !in 200..299 &&
                !(from > 0 && code == RANGE_NOT_SATISFIABLE) &&
                !(etagHeader != null && code == HttpURLConnection.HTTP_NOT_MODIFIED)
            ) {
                val rateLimited = code == TOO_MANY_REQUESTS ||
                    (code == HttpURLConnection.HTTP_FORBIDDEN && connection.getHeaderField("X-RateLimit-Remaining") == "0")
                connection.disconnect()
                throw HttpStatusException(code, current, rateLimited)
            }
            return connection
        }
        throw IOException("Too many redirects for $url")
    }

    fun isAllowedUpdateUrl(url: URL): Boolean {
        val host = url.host.lowercase(Locale.ROOT)
        if (allowLocalhostForTesting && (host == "127.0.0.1" || host == "localhost")) return true
        if (!url.protocol.equals("https", ignoreCase = true)) return false
        return host in ALLOWED_HOSTS
    }

    companion object {
        const val MAX_DOWNLOAD_BYTES = 256L * 1024 * 1024
        private const val RANGE_NOT_SATISFIABLE = 416
        private const val TOO_MANY_REQUESTS = 429
        private const val MAX_FALLBACK_SUMS_PER_CHANNEL = 2
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val ALLOWED_HOSTS = setOf(
            "api.github.com",
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com"
        )

        /** The start byte offset from a `Content-Range: bytes 100-199/200` header. */
        fun rangeStartOf(contentRange: String?): Long? {
            val raw = contentRange?.trim() ?: return null
            if (!raw.startsWith("bytes ", ignoreCase = true)) return null
            val rangePart = raw.substring(6).trim().substringBefore('/', "")
            if (!rangePart.contains('-')) return null
            return rangePart.substringBefore('-').trim().toLongOrNull()?.takeIf { it >= 0L }
        }

        /** The total size from a `Content-Range: bytes 100-199/200` header. */
        fun totalOf(contentRange: String?): Long? = contentRange?.substringAfterLast('/', "")?.trim()?.toLongOrNull()

        /** The SHA-256 of [file] (lowercase hex). */
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        fun safeAssetName(name: String): String {
            val clean = File(name).name
            if (clean.isEmpty() || clean == "." || clean == ".." || clean != name || '\\' in name || '\u0000' in name) {
                throw IOException("Invalid update asset name: $name")
            }
            return clean
        }

        const val RELEASES_API =
            "https://api.github.com/repos/${AppInfo.REPO_OWNER}/${AppInfo.REPO_NAME}/releases?per_page=30"
        const val RELEASES_ATOM =
            "https://github.com/${AppInfo.REPO_OWNER}/${AppInfo.REPO_NAME}/releases.atom"
        const val RELEASE_DOWNLOAD_BASE =
            "https://github.com/${AppInfo.REPO_OWNER}/${AppInfo.REPO_NAME}/releases/download"
    }
}

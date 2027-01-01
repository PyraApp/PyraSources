package com.pyramanga.app.domain.source.kit

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.DesktopSite
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.utils.CloudflareChallengeException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.net.URLEncoder
import javax.net.ssl.SSLException
import java.time.OffsetDateTime
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shared HTTP plumbing for sources (HTML or JSON). It contains no parsing: every source
 * parses its own site. Its only job is to turn transport problems into [SourceException]
 * so a failure is always reported as what it really is.
 */
abstract class HttpMangaSource(
    protected val httpClient: OkHttpClient
) : MangaSource {

    protected open fun defaultHeaders(): Map<String, String> = mapOf(
        "Referer" to "$baseUrl/",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    )

    // A local request tag keeps the layout in the connector and off the network.
    protected open fun catalogueLayout(): Array<String>? = null

    protected fun resolveUrl(rawUrlOrPath: String): String {
        val trimmed = rawUrlOrPath.trim()
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$baseUrl$trimmed"
            else -> "$baseUrl/$trimmed"
        }
    }

    /** GET [urlOrPath] and return the body, or throw a typed [SourceException]. */
    protected suspend fun fetchText(
        urlOrPath: String,
        extraHeaders: Map<String, String> = emptyMap(),
        postForm: Map<String, String>? = null,
        onHeaders: (Headers) -> Unit = {}
    ): String = send(urlOrPath, extraHeaders, postForm, if (postForm == null) catalogueLayout() else null, onHeaders)

    /**
     * For a site that fills its pages in the visitor's browser: the page is opened there and read once [ready] is shown.
     * Only what [roots] holds comes back. A list that grows while it is scrolled is scrolled until it holds [count].
     */
    protected suspend fun fetchRendered(urlOrPath: String, roots: String, ready: String, count: Int = 0): Document {
        val url = resolveUrl(urlOrPath)
        val html = send(url, emptyMap(), null, arrayOf("catalogue", roots, ready, "body", count.toString(), if (this is DesktopSite) "desktop" else "")) {}
        return withContext(Dispatchers.Default) { Jsoup.parse(html, url) }
    }

    private suspend fun send(urlOrPath: String, extraHeaders: Map<String, String>, postForm: Map<String, String>?, layout: Array<String>?, onHeaders: (Headers) -> Unit): String {
        val url = resolveUrl(urlOrPath)
        val request = Request.Builder().url(url).tag(String::class.java, id).apply {
            layout?.let { tag(Array<String>::class.java, it) }
            defaultHeaders().forEach { (k, v) -> header(k, v) }
            extraHeaders.forEach { (k, v) -> header(k, v) }
            if (postForm != null) post(FormBody.Builder().apply {
                postForm.forEach { (key, value) -> add(key, value) }
            }.build())
        }.build()

        val body = try {
            readResponse(request, onHeaders)
        } catch (error: SourceTransportFailure) {
            val failure = error.sourceError
            val wait = when {
                request.method != "GET" -> null
                failure.kind == SourceErrorKind.NETWORK && failure.cause !is SSLException -> 350L
                else -> error.retryDelay
            } ?: throw failure
            delay(wait)
            try {
                readResponse(request, onHeaders)
            } catch (second: SourceTransportFailure) {
                throw second.sourceError
            }
        }
        currentCoroutineContext()[FetchTrace]?.record(url, body)
        return body
    }

    private suspend fun readResponse(request: Request, onHeaders: (Headers) -> Unit): String {
        val url = request.url.toString()
        val response = try {
            httpClient.newCall(request).await()
        } catch (e: CloudflareChallengeException) {
            throw SourceException(SourceErrorKind.PROTECTION, id, e.challengeUrl, cause = e)
        } catch (e: IOException) {
            throw SourceTransportFailure(SourceException(SourceErrorKind.NETWORK, id,
                    "${e.javaClass.simpleName}: ${e.message.orEmpty()} ($url)", cause = e))
        }

        return withContext(Dispatchers.IO) {
            response.use { res ->
                if (res.header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true) {
                    val challengeUrl = res.request.url
                    val challenge = CloudflareChallengeException(challengeUrl.toString(), challengeUrl.host)
                    throw SourceException(SourceErrorKind.PROTECTION, id, challenge.challengeUrl, res.code, challenge)
                }
                if (!res.isSuccessful) {
                    val kind = if (res.code == 404 || res.code == 410) SourceErrorKind.NOT_FOUND else SourceErrorKind.HTTP
                    val failure = SourceException(kind, id, "HTTP ${res.code} ($url)", httpCode = res.code)
                    val retryAfter = res.header("Retry-After")
                    val retryDelay = if (res.code in TRANSIENT_STATUS) {
                        if (retryAfter == null) 350L else retryAfter.toLongOrNull()?.takeIf { it in 0..2 }?.times(1_000)
                    } else null
                    throw SourceTransportFailure(failure, retryDelay)
                }
                val text = try {
                    res.body.string()
                } catch (e: IOException) {
                    throw SourceTransportFailure(SourceException(SourceErrorKind.NETWORK, id,
                        "${e.javaClass.simpleName}: ${e.message.orEmpty()} ($url)", cause = e))
                }
                onHeaders(res.headers)
                text
            }
        }
    }

    protected suspend fun fetchDocument(
        urlOrPath: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): Document {
        val url = resolveUrl(urlOrPath)
        val html = fetchText(url, extraHeaders)
        return withContext(Dispatchers.Default) { Jsoup.parse(html, url) }
    }

    private val recentLock = Mutex()
    private var recentUrl: String? = null
    private var recentHtml: String? = null
    private var recentAt: Long = 0L

    override suspend fun clearTransientCache() {
        recentLock.withLock { recentUrl = null; recentHtml = null; recentAt = 0L }
    }

    /**
     * Like [fetchDocument], but reuses the body when the very same URL was fetched a few seconds
     * ago. Details and chapter list often live on the same page; this avoids downloading it twice.
     */
    protected suspend fun fetchDocumentReusingRecent(urlOrPath: String): Document {
        val url = resolveUrl(urlOrPath)
        val html = recentLock.withLock {
            val cached = recentHtml
            if (cached != null && recentUrl == url && System.currentTimeMillis() - recentAt < RECENT_PAGE_TTL_MS) {
                cached.also { currentCoroutineContext()[FetchTrace]?.record(url, it) }
            } else {
                fetchText(url).also {
                    recentUrl = url
                    recentHtml = it
                    recentAt = System.currentTimeMillis()
                }
            }
        }
        return withContext(Dispatchers.Default) { Jsoup.parse(html, url) }
    }

    /** The site answered, but not with the structure this source understands. */
    protected fun structureChanged(what: String): SourceException =
        SourceException(SourceErrorKind.STRUCTURE_CHANGED, id, what)

    protected fun encodeQueryParam(value: String): String =
        URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")

    private class SourceTransportFailure(val sourceError: SourceException, val retryDelay: Long? = null) : Exception(sourceError)

    companion object {
        private val TRANSIENT_STATUS = setOf(408, 500, 502, 503, 504)
        private const val RECENT_PAGE_TTL_MS = 20_000L

        private val ARABIC_INDIC_DIGITS = mapOf(
            '٠' to '0', '١' to '1', '٢' to '2', '٣' to '3', '٤' to '4',
            '٥' to '5', '٦' to '6', '٧' to '7', '٨' to '8', '٩' to '9'
        )
        private val NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)""")

        /** First number found in [text] (Arabic-Indic digits accepted); -1 when there is none. */
        fun parseChapterNumber(text: String): Float {
            val normalized = text.map { ARABIC_INDIC_DIGITS[it] ?: it }.joinToString("")
            return NUMBER_REGEX.find(normalized)?.groupValues?.get(1)?.toFloatOrNull()?.takeIf { it.isFinite() } ?: -1f
        }

        /** ISO-8601 instant ("2026-11-08T17:37:43.406439Z") to epoch millis; 0 when unparsable. */
        fun parseIsoInstant(text: String?): Long {
            if (text.isNullOrBlank()) return 0L
            // OffsetDateTime accepts both "Z" and "+00:00" on every supported Android version.
            return runCatching { OffsetDateTime.parse(text.trim()).toInstant().toEpochMilli() }.getOrDefault(0L)
        }
    }
}

/** Cancellable bridge from OkHttp to coroutines: cancelling the coroutine cancels the call. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (continuation.isActive) continuation.resume(response) else response.close()
        }
    })
}

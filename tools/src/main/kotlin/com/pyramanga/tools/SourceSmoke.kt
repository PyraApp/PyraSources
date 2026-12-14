package com.pyramanga.tools

import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.sources.PublisherSourceFactory
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.nio.file.Files
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

private val reportDir = File(System.getenv("PYRA_HEALTH_OUTPUT") ?: "build/health")
private val python = System.getenv("HEALTH_PYTHON") ?: "python"

/** Use ordinary first-party site preferences across redirects during this run only. */
private class HealthCookies : CookieJar {
    private val hosts = mutableMapOf<String, MutableList<Cookie>>()

    @Synchronized override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (!url.isHttps) return
        val stored = hosts.getOrPut(url.host) { mutableListOf() }
        val now = System.currentTimeMillis()
        for (cookie in cookies) {
            stored.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
            if (cookie.expiresAt > now) stored.add(cookie)
        }
    }

    @Synchronized override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (!url.isHttps) return emptyList()
        val now = System.currentTimeMillis()
        return hosts[url.host].orEmpty().filter { it.expiresAt > now && it.matches(url) }
    }
}

fun main(args: Array<String>): Unit = runBlocking {
    val client = OkHttpClient.Builder().cookieJar(HealthCookies()).callTimeout(Duration.ofSeconds(45)).addInterceptor { chain ->
        chain.proceed(chain.request().newBuilder().header("User-Agent", "Pyra/1.0 (Android; public source availability check)").build())
    }.build()
    val parallelism = Semaphore(4)
    try {
        val sources = PublisherSourceFactory().create(client).filter { args.isEmpty() || it.id in args }
        require(sources.isNotEmpty() && sources.map { it.id }.containsAll(args.toList()))
        reportDir.mkdirs()
        val results = sources.map { source -> async(Dispatchers.IO) {
            parallelism.withPermit { probe(client, source) }
        } }.awaitAll()
        File(reportDir, "report.json").writeText(JsonArray(results).toString())
        check(results.all { it["status"]?.jsonPrimitive?.content == "ok" }) { "See build/health/report.json for incomplete source journeys" }
    } finally {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}

private suspend fun probe(client: OkHttpClient, source: MangaSource): JsonObject {
    var stage = "catalogue"
    var chapterId = ""
    var checked = 0
    var errorKind = ""
    val counts = mutableMapOf<String, Int>()
    val unavailableWorks = mutableListOf<String>()
    var workUrl = ""
    var chapterUrl = ""
    val outcome = runCatching {
        val catalogue = source.browseManga(1, source.capabilities.defaultSortOrder).items
        check(catalogue.isNotEmpty()) { "Catalogue returned no works" }
        val sample = catalogue.take(4).firstNotNullOfOrNull { work ->
            workUrl = work.url
            stage = "details"
            val details = source.getMangaDetails(work.url)
            check(details.id == work.id) { "Work identity changed" }
            stage = "chapters"
            val chapters = source.getChapterList(details.url)
            check(chapters.distinctBy { it.id }.size == chapters.size) { "Duplicate chapter IDs" }
            val public = chapters.filterNot { it.isLocked }
            if (public.isEmpty()) {
                unavailableWorks += work.url
                null
            } else details to public
        } ?: error("No public chapters in the inspected works")
        val (details, public) = sample
        for (chapter in listOf(public.last(), public.first()).distinctBy { it.id }) {
            chapterId = chapter.id
            chapterUrl = chapter.url
            checked = 0
            stage = "pages"
            val content = try {
                source.getChapterContent(chapter.url)
            } catch (failure: SourceException) {
                if (failure.kind != SourceErrorKind.STRUCTURE_CHANGED) throw failure
                if (source !is RenderedChapterSource) throw failure
                null
            }
            val pages = if (content?.isComplete == true) content.pages else {
                val rendered = (source as? RenderedChapterSource)?.renderedChapterRequest(chapter.url)
                check(rendered != null) {
                    val available = content?.pages?.size ?: 0
                    val withheld = content?.withheldPageCount
                    "Publisher did not expose the complete chapter ($available available, ${withheld ?: "unknown"} withheld)"
                }
                val expected = content?.let { it.pages.size + it.withheldPageCount }
                val result = helper("render", rendered.url, expected?.toString().orEmpty(), selector = rendered.imageSelector)
                Json.parseToJsonElement(result).jsonArray.mapIndexed { index, value ->
                    Page(index, chapter.url, value.jsonPrimitive.content, source.imageRequestHeaders(chapter.url))
                }
            }
            check(pages.isNotEmpty() && pages.indices.all { pages[it].index == it }) { "Invalid page sequence" }
            check(pages.distinctBy { it.imageUrl }.size == pages.size) { "Repeated page URL" }
            stage = "images"
            for (page in pages) {
                if (!page.imageUrl.matches(VERIFIED_BROWSER_IMAGE)) verifyImage(client, source.id, page)
                checked++
            }
            counts[chapterId] = checked
        }
        if (source.capabilities.supportsSearch) {
            stage = "search"
            check(source.searchManga(details.title, 1).items.any { it.id == details.id }) { "Work missing from title search" }
        }
    }
    val failure = outcome.exceptionOrNull()
    if (failure is CancellationException) throw failure
    if (failure is SourceException) errorKind = failure.kind.name
    val report = buildJsonObject {
        put("id", source.id)
        put("status", if (failure == null) "ok" else "failed")
        put("stage", stage)
        put("kind", errorKind)
        put("configurableLayout", source.javaClass.simpleName == "HtmlCatalogueSource" || source.id == "lavascans")
        put("workUrl", workUrl)
        put("worksWithoutPublicChapters", JsonArray(unavailableWorks.map(::JsonPrimitive)))
        put("chapter", chapterId)
        put("chapterUrl", chapterUrl)
        put("verifiedImages", checked)
        put("chapters", buildJsonObject { counts.forEach { (id, count) -> put(id, count) } })
        if (failure != null) put("error", failure.message.orEmpty().take(350))
    }
    // Keep completed checks if a long multi-source run is interrupted.
    File(reportDir, "${source.id}.json").writeText(report.toString())
    println("${source.id} ${report["status"]} $stage ($checked images)")
    return report
}

private val VERIFIED_BROWSER_IMAGE = Regex("verified-image:[0-9a-f]{64}")

private suspend fun verifyImage(client: OkHttpClient, sourceId: String, page: Page) {
    val request = Request.Builder().url(page.imageUrl).apply {
        page.headers.forEach { (key, value) -> header(key, value) }
        header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
    }.build()
    val file = Files.createTempFile("pyra-page-", ".image").toFile()
    try {
        for (attempt in 1..2) {
            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val kind = when {
                            response.header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true -> SourceErrorKind.PROTECTION
                            response.code == 404 || response.code == 410 -> SourceErrorKind.NOT_FOUND
                            else -> SourceErrorKind.HTTP
                        }
                        throw SourceException(kind, sourceId,
                            "Page ${page.index + 1}: HTTP ${response.code} (${response.request.url.host})", response.code)
                    }
                    val max = 64L * 1024 * 1024
                    check(response.body.contentLength() <= max)
                    response.body.byteStream().use { input -> file.outputStream().use { out ->
                        val buffer = ByteArray(32768)
                        var written = 0L
                        while (true) {
                            val size = input.read(buffer)
                            if (size < 0) break
                            written += size
                            check(written <= max) { "Page exceeds image size limit" }
                            out.write(buffer, 0, size)
                        }
                    } }
                }
                break
            } catch (error: IOException) {
                if (error is SourceException) throw error
                if (attempt == 2) {
                    val detail = if (error is UnknownHostException) "DNS could not resolve ${request.url.host}"
                        else error.message.orEmpty()
                    throw SourceException(SourceErrorKind.NETWORK, sourceId, "Page ${page.index + 1}: $detail", cause = error)
                }
                delay(1500)
            }
        }
        helper("decode", file.absolutePath)
    } finally { file.delete() }
}

private fun helper(vararg args: String, selector: String? = null): String {
    val builder = ProcessBuilder(listOf(python, "tools/health_media.py") + args).redirectErrorStream(true)
    // Windows command-line parsing can strip quotes from CSS attribute selectors.
    selector?.let { builder.environment()["PYRA_HEALTH_READER_SELECTOR"] = it }
    val process = builder.start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    check(process.waitFor() == 0) { output.takeLast(350) }
    return output.trim()
}

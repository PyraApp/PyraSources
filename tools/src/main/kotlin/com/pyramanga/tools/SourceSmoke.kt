package com.pyramanga.tools

import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.sources.PublisherSourceFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request

private val reportDir = File("build/health")
private val python = System.getenv("HEALTH_PYTHON") ?: "python"

fun main(args: Array<String>): Unit = runBlocking {
    val client = OkHttpClient.Builder().callTimeout(Duration.ofSeconds(45)).addInterceptor { chain ->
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
            val pages = try {
                source.getChapterContent(chapter.url).also {
                    check(it.withheldPageCount == 0) { "Publisher withheld ${it.withheldPageCount} pages" }
                }.pages
            } catch (failure: SourceException) {
                if (failure.kind != SourceErrorKind.STRUCTURE_CHANGED) throw failure
                val rendered = (source as? RenderedChapterSource)?.renderedChapterRequest(chapter.url) ?: throw failure
                val result = try {
                    helper("render", rendered.url, rendered.imageSelector)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    throw SourceException(failure.kind, source.id,
                        "Public renderer did not return images: ${error.message.orEmpty().lineSequence().lastOrNull { it.isNotBlank() }}",
                        cause = error)
                }
                Json.parseToJsonElement(result).jsonArray.mapIndexed { index, value ->
                    Page(index, chapter.url, value.jsonPrimitive.content, source.imageRequestHeaders(chapter.url))
                }
            }
            check(pages.isNotEmpty() && pages.indices.all { pages[it].index == it }) { "Invalid page sequence" }
            check(pages.distinctBy { it.imageUrl }.size == pages.size) { "Repeated page URL" }
            stage = "images"
            for (page in pages) {
                verifyImage(client, page)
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
        put("configurableLayout", source.javaClass.simpleName == "HtmlCatalogueSource")
        put("workUrl", workUrl)
        put("worksWithoutPublicChapters", JsonArray(unavailableWorks.map(::JsonPrimitive)))
        put("chapter", chapterId)
        put("chapterUrl", chapterUrl)
        put("verifiedImages", checked)
        put("chapters", buildJsonObject { counts.forEach { (id, count) -> put(id, count) } })
        if (failure != null) put("error", failure.message.orEmpty().take(350))
    }
    println("${source.id} ${report["status"]} $stage ($checked images)")
    return report
}

private suspend fun verifyImage(client: OkHttpClient, page: Page) {
    val request = Request.Builder().url(page.imageUrl).apply {
        page.headers.forEach { (key, value) -> header(key, value) }
        header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
    }.build()
    val file = Files.createTempFile("pyra-page-", ".image").toFile()
    try {
        for (attempt in 1..2) {
            try {
                client.newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "Page ${page.index + 1}: HTTP ${response.code}" }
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
                if (attempt == 2) throw error
                delay(1500)
            }
        }
        helper("decode", file.absolutePath)
    } finally { file.delete() }
}

private fun helper(vararg args: String): String {
    val process = ProcessBuilder(listOf(python, "tools/health_media.py") + args).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    check(process.waitFor() == 0) { output.takeLast(350) }
    return output.trim()
}

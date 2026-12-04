package com.pyramanga.tools

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.sources.PublisherSourceFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.Duration

/** Optional live verification, deliberately separate from deterministic CI fixture tests. */
fun main(args: Array<String>): Unit = runBlocking {
    val client = OkHttpClient.Builder().callTimeout(Duration.ofSeconds(18)).addInterceptor { chain ->
        chain.proceed(chain.request().newBuilder().header("User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36").build())
    }.build()
    val parallelism = Semaphore(6)
    try {
        PublisherSourceFactory().create(client).filter { args.isEmpty() || it.id in args }.map { source ->
            async(Dispatchers.IO) {
                parallelism.withPermit {
                    val output = mutableListOf(source.id)
                    runCatching {
                        val catalogue = source.browseManga(1, source.capabilities.defaultSortOrder)
                        check(catalogue.items.isNotEmpty()) { "empty catalogue" }
                        output += "catalogue=${catalogue.items.size}"
                        val work = catalogue.items.first()
                        val details = source.getMangaDetails(work.url)
                        check(work.id == details.id)
                        output += "work=${details.id}"
                        val chapters = source.getChapterList(details.url)
                        output += "chapters=${chapters.size}"
                        val chapter = chapters.lastOrNull { !it.isLocked } ?: error("no public chapter")
                        val pages = try { source.getChapterContent(chapter.url) }
                        catch (error: SourceException) {
                            if (error.kind == SourceErrorKind.STRUCTURE_CHANGED &&
                                (source as? RenderedChapterSource)?.renderedChapterRequest(chapter.url) != null)
                                return@runCatching "reader needs Android WebView"
                            throw error
                        }
                        check(pages.pages.isNotEmpty()) { "empty reader" }
                        output += "pages=${pages.pages.size}"
                        val image = pages.pages.first()
                        val request = Request.Builder().url(image.imageUrl).apply {
                            image.headers.forEach { (key, value) -> header(key, value) }
                            header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                        }.build()
                        client.newCall(request).execute().use {
                            check(it.isSuccessful && it.header("Content-Type").orEmpty().startsWith("image/")) {
                                "image HTTP ${it.code} ${it.header("Content-Type")}"
                            }
                        }
                        output += "image=ok"
                        if (source.capabilities.supportsSearch) {
                            val search = source.searchManga(details.title, 1)
                            check(search.items.isNotEmpty()) { "empty search" }
                            output += "search=${search.items.size}"
                        }
                        "ok"
                    }.onSuccess { output += it }.onFailure { output += "error=${it.message}" }
                    println(output.joinToString(" "))
                }
            }
        }.awaitAll()
    } finally {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}

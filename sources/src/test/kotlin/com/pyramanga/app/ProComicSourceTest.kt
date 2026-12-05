package com.pyramanga.app

import com.pyramanga.app.data.remote.sources.ProComicSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ProComicSourceTest {
    @Test fun publicCatalogueRetriesTransientResponsesAndKeepsPublisherChapterRestrictions() = runBlocking {
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            var status = 200
            val body = when (request.url.encodedPath) {
                "/api/public/series/search" -> {
                    if (requests.incrementAndGet() == 1) status = 503
                    """{"data":[{"id":51,"slug":"public-series","title":"Public series","type":"manhua"},
                        {"id":52,"slug":"some-novel","title":"Some novel","type":"novel"}],"meta":{"pages":2}}"""
                }
                "/ar/public-series-51" -> frame("""{"series":{"id":51,"title":"Public series","type":"manhua"}}""")
                "/api/public/manhua/51/chapters" -> """{"total":2,"data":[
                    {"id":103,"content_id":51,"chapter_number":"2","language":"AR","lockedByCoins":true},
                    {"id":102,"content_id":51,"chapter_number":"1","language":"AR"}]}"""
                "/ar/chapter/public-series-1-102" -> frame("""{"chapterId":102,"images":[
                    {"desktop":"https://app.procomic.pro/chapter/page-1.webp"},
                    {"desktop":"https://app.procomic.pro/chapter/page-2.webp"}],"protectionV2":null,"deferredMedia":null}""")
                "/ar/chapter/public-series-2-103" -> frame("""{"chapterId":103,"options":{"coins":5}}""")
                "/ar/chapter/public-series-3-104" -> frame("""{"chapterId":104,"images":[
                    {"desktop":"https://app.procomic.pro/chapter/preview.webp"}],"deferredMedia":{"splitIndex":1}}""")
                else -> error("Unexpected ProComic request: ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("response")
                .body(body.toResponseBody()).build()
        }.build()

        val source = ProComicSource(client)
        val catalogue = source.searchManga("Public series", 1)
        val work = catalogue.items.single()
        assertTrue(catalogue.hasNextPage)
        assertEquals(2, requests.get())
        assertEquals(work.id, source.getMangaDetails(work.url).id)
        val chapters = source.getChapterList(work.url)
        assertTrue(chapters.first().isLocked)
        val free = source.getChapterContent(chapters.last().url)
        assertTrue(free.isComplete)
        assertEquals(listOf(0, 1), free.pages.map { it.index })
        for (url in listOf(chapters.first().url, "${source.baseUrl}/ar/chapter/public-series-3-104")) {
            val failure = runCatching { source.getChapterContent(url) }.exceptionOrNull()
            assertEquals(SourceErrorKind.LOCKED, (failure as? SourceException)?.kind)
        }
    }

    private fun frame(props: String): String =
        "<script>self.__next_f.push([1,${JsonPrimitive("1:[\"$\",\"\$L2\",null,${Json.parseToJsonElement(props)}]\n")}])</script>"
}

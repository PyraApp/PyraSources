package com.pyramanga.tests.dilar

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.dilar.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class DilarTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun dilarKeepsPersistentLocksAndUsesTheDeadlineOfTheApplicableRestrictions() = runBlocking {
        val backend = OkHttpClient.Builder().addInterceptor { chain ->
            val body = """{"chapters":[
                {"chapter":"3.00","app_only":true,"app_only_until":"2090-01-01T00:00:00Z",
                 "releases":[{"id":"13","app_only":true,"app_only_until":"2090-01-02T00:00:00Z"}]},
                {"chapter":"2.00","app_only":true,"app_only_until":"2020-01-01T00:00:00Z","releases":[{"id":"12"}]},
                {"chapter":"1.00","lock":true,"app_only":true,"app_only_until":"2090-01-01T00:00:00Z","releases":[{"id":"11"}]}
            ]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val source = installedSources(backend).single { it.id == "dilar" }
        val chapters = source.getChapterList("https://dilar.tube/series/42/Work")
        assertEquals(listOf("13", "12", "11"), chapters.map { it.id })
        assertEquals(listOf(true, false, true), chapters.map { it.isLocked })
        assertEquals(java.time.Instant.parse("2090-01-02T00:00:00Z").toEpochMilli(), chapters.first().unlockAtMillis)
        assertEquals(listOf(null, null), chapters.drop(1).map { it.unlockAtMillis })
    }
    @Test fun dilarDoesNotMistakeLazyPreviewForCompleteChapter() = runBlocking {
        val source = installedSources(handler {
            """<div class="mpg-filtered" data-page-index="0"><img src="/uploads/releases/first.jpg"></div>
               <div class="mpg-filtered" data-page-index="1"></div>"""
        }).single { it.id == "dilar" }
        val chapter = "https://dilar.tube/reader/42/Work/1?release=12"
        val result = source.getChapterContent(chapter)
        assertFalse(result.isComplete)
        assertEquals(1, result.withheldPageCount)
        assertEquals(listOf(0), result.pages.map { it.index })
        assertEquals(chapter, (source as RenderedChapterSource).renderedChapterRequest(chapter)?.url)
    }
    @Test fun dilarSearchUsesTheTitleAndFiltersNovelsFromTheResponse() = runBlocking {
        val backend = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertEquals("""{"query":"Not Even Married","page":1}""", body)
            val response = """{"total":3,"page":1,"perPage":2,"rows":[
                {"id":"42","title":"Not Even Married","series_type_id":"2"},
                {"id":"43","title":"Novel","series_type_id":"99"}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody()).build()
        }.build()
        val dilar = installedSources(backend).single { it.id == "dilar" }
        val page = dilar.searchManga(" Not Even Married ", 1)
        assertEquals(listOf("42"), page.items.map { it.id })
        assertTrue(page.hasNextPage)
    }
}

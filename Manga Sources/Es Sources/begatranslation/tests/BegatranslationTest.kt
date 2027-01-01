package com.pyramanga.tests.begatranslation

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.begatranslation.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class BegatranslationTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun begaArchiveListsSeriesAndSkipsChapterAndOffsiteLinks() = runBlocking {
        val source = installedSources(handler { host ->
            assertEquals("begatranslation.com", host)
            """
                <div class="page-item-detail manga">
                  <a href="/series/moon/"><img alt="Moon" src="/moon.webp"></a>
                  <a href="/series/moon/1/">Chapter 1</a>
                </div>
                <div class="page-item-detail manga"><a href="https://example.com/series/sun/">Sun</a></div>
                <div class="page-item-detail manga"><a href="/series/moon/1/">Chapter 1</a></div>
                <div class="post-title"><h1>Moon</h1></div>
                <li class="wp-manga-chapter"><a href="/series/moon/1/">1</a></li>
                <div class="reading-content"><div class="page-break"><img src="/pages/1.jpg"></div></div>
            """.trimIndent()
        }).single { it.id == "begatranslation" }
        val entry = source.browseManga(1, source.capabilities.defaultSortOrder).items.single()
        assertEquals("moon", entry.id)
        assertEquals("https://begatranslation.com/series/moon/", entry.url)
        assertEquals(entry.id, source.searchManga("Moon", 1).items.single().id)
        val chapter = source.getChapterList(entry.url).single()
        assertEquals(entry.url + "1/", chapter.url)
        assertEquals("https://begatranslation.com/pages/1.jpg", source.getChapterContent(chapter.url).pages.single().imageUrl)
    }
}

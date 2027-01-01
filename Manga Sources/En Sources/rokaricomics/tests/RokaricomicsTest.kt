package com.pyramanga.tests.rokaricomics

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.rokaricomics.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class RokaricomicsTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun rokariReportsThePriceBadgeAsLockedAndKeepsFreeChaptersReadable() = runBlocking {
        val sourceClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val content = when (request.url.encodedPath) {
                "/manga/test-comic/" -> """
                    <div id="chapterlist"><ul>
                      <li><div class="chbox"><div class="eph-num">
                        <a href="/test-comic-chapter-2/"><span class="chapternum">Chapter 2</span></a>
                      </div><span class="text-gold">100</span></div></li>
                      <li><div class="chbox"><div class="eph-num">
                        <a href="/test-comic-chapter-1/"><span class="chapternum">Chapter 1</span></a>
                      </div></div></li>
                    </ul></div>
                """.trimIndent()
                "/test-comic-chapter-2/" -> """<div class="lock-card"><p class="lock-status">Purchase to read</p></div>"""
                "/test-comic-chapter-1/" -> """<div id="readerarea"><img src="https://rokaricomics.com/page-one.jpg"></div>"""
                else -> error("Unexpected request: ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(content.toResponseBody()).build()
        }.build()
        val source = installedSources(sourceClient).single { it.id == "rokaricomics" }
        val chapters = source.getChapterList("${source.baseUrl}/manga/test-comic/")
        assertEquals(listOf(2f, 1f), chapters.map { it.number })
        assertEquals(listOf(true, false), chapters.map { it.isLocked })
        assertEquals(SourceErrorKind.LOCKED, runCatching { source.getChapterContent(chapters[0].url) }
            .exceptionOrNull().let { (it as? SourceException)?.kind })
        assertEquals("https://rokaricomics.com/page-one.jpg", source.getChapterContent(chapters[1].url).pages.single().imageUrl)
    }
}

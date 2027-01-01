package com.pyramanga.tests.asmotoon

import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.asmotoon.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AsmotoonTest {


    @Test fun findsWorkAndKeepsLockedChapterSeparateFromPublicReader() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val contents = when (request.url.encodedPath) {
                "/recently-updated" -> """
                    <article class="ru-card">
                      <a class="ru-cover" href="/hero-yukio"><img data-src="https://example.org/cover.avif"></a>
                      <h2><a href="/hero-yukio">Hero Yukio</a></h2>
                    </article>
                    <a class="ru-page" aria-label="Next page" href="/recently-updated?page=2"></a>
                """
                "/hero-yukio" -> """
                    <h1 class="l2-title">Hero Yukio</h1>
                    <div id="chapters-list" data-series-uid="65d3e8c369e" data-series-slug="hero-yukio"></div>
                """
                "/" -> if (request.url.queryParameter("_chapters_html") == "1") {
                    assertEquals("65d3e8c369e", request.url.queryParameter("series_uid"))
                    assertEquals("hero-yukio", request.url.queryParameter("series_slug"))
                    buildJsonObject {
                        put("success", true)
                        put("chapter_count", 2)
                        put("rows_html", """
                            <a class="chapter-row" href="/hero-yukio-chapter-2" data-ch-uid="002"
                               data-series-slug="hero-yukio" data-ch-label="Chapter 2" data-ch-locked="1"
                               data-ch-free-at="2000000000"></a>
                            <a class="chapter-row" href="/hero-yukio-chapter-1" data-ch-uid="001"
                               data-series-slug="hero-yukio" data-ch-label="Chapter 1" data-ch-locked="0"></a>
                        """)
                    }.toString()
                } else {
                    assertEquals("Hero Yukio", request.url.queryParameter("q"))
                    """<div id="series-grid"><a href="/hero-yukio"><h2>Hero Yukio</h2></a></div>"""
                }
                "/hero-yukio-chapter-1" -> """
                    <img src="https://example.org/logo.svg">
                    <img class="reader-page" data-page="1" src="https://example.org/001.avif">
                    <img class="reader-page" data-page="2" src="https://example.org/002.avif">
                """
                else -> error("Unexpected URL ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(contents.toResponseBody()).build()
        }.build()
        val source = installedSources(client).single { it.id == "asmotoon" }
        val catalogue = source.browseManga(1, MangaSortOrder.LATEST, null)
        assertTrue(catalogue.hasNextPage)
        assertEquals("Hero Yukio", catalogue.items.single().title)
        val search = source.searchManga("Hero Yukio", 1)
        assertEquals("hero-yukio", search.items.single().id)
        val details = source.getMangaDetails(search.items.single().url)
        assertEquals("en", details.contentLanguage)
        val chapters = source.getChapterList(details.url)
        assertTrue(chapters.first().isLocked)
        assertEquals(2_000_000_000_000L, chapters.first().unlockAtMillis)
        assertFalse(chapters.last().isLocked)
        val content = source.getChapterContent(chapters.last().url)
        assertEquals(listOf("https://example.org/001.avif", "https://example.org/002.avif"), content.pages.map { it.imageUrl })
        assertEquals(chapters.last().url, content.pages.first().headers["Referer"])
    }
}

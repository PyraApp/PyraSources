package com.pyramanga.tests.mangalik

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.mangalik.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class MangalikTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun migratedCataloguePreservesOldBookmarksAndOnlyAcceptsBothPublisherHosts() = runBlocking {
        val source = installedSources(handler { host ->
            assertEquals("mangaleknet.com", host)
            """
                <div class="page-item-detail"><a title="Moon" href="/manga/moon/">Moon</a></div>
                <div class="js-blocked-screen"><h1>Access Denied</h1></div>
                <div class="post-title"><h1>Moon</h1></div>
                <li class="wp-manga-chapter"><a href="https://mangaleknet.com/manga/moon/1/">1</a></li>
                <li class="wp-manga-chapter"><a href="https://mangalik.net.example/manga/moon/2/">2</a></li>
                <div class="reading-content"><div class="page-break"><img src="/pages/1.jpg"></div></div>
            """.trimIndent()
        }).single { it.id == "mangalik" }
        val saved = "https://mangalik.net/manga/moon/"
        val current = "https://mangaleknet.com/manga/moon/"
        assertEquals(current, source.browseManga(1, source.capabilities.defaultSortOrder).items.single().url)
        val details = source.getMangaDetails(saved)
        assertEquals("Moon", details.title)
        assertEquals(current, details.url)
        val chapter = source.getChapterList(saved).single()
        assertEquals(saved + "1/", chapter.id)
        assertEquals(current + "1/", chapter.url)
        assertEquals("https://mangaleknet.com/pages/1.jpg", source.getChapterContent(chapter.id).pages.single().imageUrl)
    }
}

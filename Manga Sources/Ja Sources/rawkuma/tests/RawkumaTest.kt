package com.pyramanga.tests.rawkuma

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.rawkuma.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class RawkumaTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun rawkumaLatestAndAdvancedSearchPreserveActualResultsAndPagination() {
        val source = RawkumaSource(client)
        val latest = source.parseMangaList(Jsoup.parse(fixture("raw-latest.html"), "${source.baseUrl}/latest-update/"), 1)
        assertEquals("ninja-no-kishi", latest.items.first().id)
        assertEquals("ja", latest.items.first().contentLanguage)
        assertTrue(latest.hasNextPage)
        val search = source.parseMangaList(Jsoup.parse(fixture("raw-search.html"), "${source.baseUrl}/library/"), 1)
        assertEquals(1, search.items.size)
        assertEquals("one-piece", search.items.single().id)
        assertFalse(search.hasNextPage)
        val popular = source.parseMangaList(Jsoup.parse(fixture("raw-popular.html"), "${source.baseUrl}/library/"), 1)
        assertTrue(popular.hasNextPage)
    }
    @Test fun rawkumaSchemaDetailsAndChapterRowsRetainNativeFields() {
        val source = RawkumaSource(client)
        val url = "${source.baseUrl}/manga/one-piece/"
        val document = Jsoup.parse(fixture("raw-details.html"), url)
        val manga = source.parseMangaDetails(document)
        val chapters = source.parseChapters(document, url)
        assertEquals("One Piece", manga.title)
        assertEquals("ODA Eiichiro", manga.author)
        assertEquals(8.89f, manga.rating ?: 0f, 0.01f)
        assertEquals(893, manga.ratingCount)
        assertTrue(manga.alternativeTitles.contains("ワンピース"))
        assertEquals("rawkuma", manga.sourceId)
        assertEquals("ja", manga.contentLanguage)
        assertEquals(1197f, chapters.first().number, 0f)
        assertEquals("chapter-1197.430413", chapters.first().id)
        assertEquals("Chapter 1197", chapters.first().title)
        assertTrue(chapters.first().dateUpload > 0)
    }
    @Test fun rawkumaReaderExcludesSiteLogosAndUsesEveryActualPage() {
        val source = RawkumaSource(client)
        val url = "${source.baseUrl}/manga/one-piece/chapter-1197.430413/"
        val content = source.parseChapterContent(Jsoup.parse(fixture("raw-reader.html"), url), url)
        assertEquals(15, content.pages.size)
        assertTrue(content.isComplete)
        assertEquals("https://cdn.rawkuma.com/o/one-piece-raw/1197/1.jpg", content.pages.first().imageUrl)
        assertEquals("https://rawkuma.net/", content.pages.first().headers["Referer"])
    }
    @Test fun rawkumaSeriesUsesWorkScopedChapterIdsAndKeepsGaps() {
        val source = RawkumaSource(client)
        val url = "${source.baseUrl}/series/alpha"
        val doc = Jsoup.parse("""
            <article class="v17LatestCard"><a href="/series/alpha"><img src="/cover.jpg"></a>
                <span class="v17LatestTitle">Alpha</span></article>
            <div class="chapterRowV11"><a class="chapterMainLink" href="/series/alpha/chapter/5">Chapter 5</a></div>
            <div class="readerPages"><div class="readerPageBox">
                <img class="readerPage" src="/one.jpg"><img class="readerPage"><img class="readerPage" src="/three.jpg">
            </div></div>
        """, url)
        assertEquals("Alpha", source.parseMangaList(doc, 1).items.single().title)
        val chapter = source.parseChapters(doc, url).single()
        assertEquals("/series/alpha/chapter/5", chapter.id)
        val content = source.parseChapterContent(doc, chapter.url)
        assertEquals(listOf(0, 2), content.pages.map { it.index })
        assertEquals(1, content.withheldPageCount)
    }
}

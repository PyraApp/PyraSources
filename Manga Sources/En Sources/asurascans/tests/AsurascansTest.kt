package com.pyramanga.tests.asurascans

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.asurascans.*
import com.pyramanga.sources.rawkuma.RawkumaSource
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class AsurascansTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun asuraNativeCatalogueKeepsSourceIdentityOrderAndPagination() {
        val source = AsuraScansSource(client)
        val page = source.parseMangaList(fixture("asura-catalog.json"), 1)
        assertEquals("immortals-way-of-life", page.items.first().id)
        assertEquals("Immortal’s Way of Life", page.items.first().title)
        assertEquals("asurascans", page.items.first().sourceId)
        assertTrue(page.items.first().url.endsWith("/comics/immortals-way-of-life-7ba78ec7"))
        assertEquals("en", page.items.first().contentLanguage)
        assertNull(page.items.first().ratingCount)
        assertTrue(page.hasNextPage)
    }
    @Test fun asuraDetailsAndChaptersPreserveNativeMetadata() {
        val source = AsuraScansSource(client)
        val manga = source.parseMangaDetails(fixture("asura-details.json"))
        val chapters = source.parseChapters(fixture("asura-chapters.json"), manga)
        assertEquals("Winter Aircon", manga.author)
        assertEquals("Roby", manga.artist)
        assertTrue(manga.description.contains("Roberta"))
        assertTrue(manga.alternativeTitles.isNotEmpty())
        assertEquals("262854", chapters.first().id)
        assertEquals(37f, chapters.first().number, 0f)
        assertTrue(chapters.first().url.endsWith("/chapter/37"))
        assertEquals("en", chapters.first().language)
        assertTrue(chapters.first().dateUpload > 0)
    }
    @Test fun asuraReaderUsesActualPagesAndSourceImageHeaders() {
        val source = AsuraScansSource(client)
        val url = "${source.baseUrl}/comics/immortals-way-of-life-7ba78ec7/chapter/37"
        val content = source.parseChapterContent(fixture("asura-reader.json"), url)
        assertEquals(20, content.pages.size)
        assertTrue(content.isComplete)
        assertTrue(content.pages.first().imageUrl.startsWith("https://cdn.asurascans.com/asura-images/chapters/"))
        assertEquals("https://asurascans.com/", content.pages.first().headers["Referer"])
        assertEquals(0, content.pages.first().index)
    }
    @Test fun asuraPaidChapterIsReportedLockedWithoutInventingPages() {
        val source = AsuraScansSource(client)
        val failure = assertThrows(SourceException::class.java) {
            source.parseChapterContent(fixture("asura-locked.json"), "${source.baseUrl}/comics/immortals-way-of-life-7ba78ec7/chapter/38")
        }
        assertEquals(SourceErrorKind.LOCKED, failure.kind)
    }
    @Test fun asuraChapterListOnlyPublishesADeadlineForLockedChapters() {
        val source = AsuraScansSource(client)
        val manga = source.parseMangaDetails(fixture("asura-details.json"))
        val catalogue = fixture("asura-chapters.json")
        assertNull(source.parseChapters(catalogue, manga).first().unlockAtMillis)
        val locked = source.parseChapters(catalogue.replaceFirst("\"is_premium\": false", "\"is_premium\": true"), manga).first()
        assertTrue(locked.isLocked)
        assertEquals(java.time.Instant.parse("2026-11-10T18:47:29.962Z").toEpochMilli(), locked.unlockAtMillis)
    }
    @Test fun changedResponsesFailInsteadOfSilentlyReturningEmptyContent() {
        val asura = AsuraScansSource(client)
        assertEquals(SourceErrorKind.STRUCTURE_CHANGED, assertThrows(SourceException::class.java) {
            asura.parseMangaList("<html>Maintenance</html>", 1)
        }.kind)
        val raw = RawkumaSource(client)
        assertEquals(SourceErrorKind.STRUCTURE_CHANGED, assertThrows(SourceException::class.java) {
            raw.parseChapterContent(Jsoup.parse("<html><body>Maintenance</body></html>", raw.baseUrl), raw.baseUrl)
        }.kind)
    }
    @Test fun purchasedPremiumChapterIsReadableOnlyWhenTheReaderAlsoConfirmsAccess() {
        val source = AsuraScansSource(client)
        val manga = source.parseMangaDetails(fixture("asura-details.json"))
        val rows = fixture("asura-chapters.json").replaceFirst(""""is_premium": false""", """"is_premium": true, "has_access": true""")
        val chapter = source.parseChapters(rows, manga).first()
        assertFalse(chapter.isLocked)
        assertNull(chapter.unlockAtMillis)
        val reader = fixture("asura-reader.json").replace(""""is_premium": false""", """"is_premium": true""")
        assertTrue(source.parseChapterContent(reader, chapter.url).pages.isNotEmpty())
        assertThrows(SourceException::class.java) { source.parseChapterContent(fixture("asura-locked.json"), chapter.url) }
    }
}

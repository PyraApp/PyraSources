package com.pyramanga.app

import com.pyramanga.app.data.remote.sources.AsuraScansSource
import com.pyramanga.app.data.remote.sources.RawkumaSource
import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.sources.PublisherSourceFactory
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

/** Trimmed public responses fetched on 2026-11-19, never shipped as application data. */
class NewPublisherSourcesTest {
    private val client = OkHttpClient()
    private fun fixture(name: String) = checkNotNull(javaClass.classLoader?.getResourceAsStream("sources/$name"))
        .bufferedReader(Charsets.UTF_8).use { it.readText() }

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
        val source = PublisherSourceFactory().create(sourceClient).single { it.id == "rokaricomics" }
        val chapters = source.getChapterList("${source.baseUrl}/manga/test-comic/")
        assertEquals(listOf(2f, 1f), chapters.map { it.number })
        assertEquals(listOf(true, false), chapters.map { it.isLocked })
        assertEquals(SourceErrorKind.LOCKED, runCatching { source.getChapterContent(chapters[0].url) }
            .exceptionOrNull().let { (it as? SourceException)?.kind })
        assertEquals("https://rokaricomics.com/page-one.jpg", source.getChapterContent(chapters[1].url).pages.single().imageUrl)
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

    @Test fun timedHtmlChaptersKeepTheirDeadlineOnTheCorrectRow() = runBlocking {
        val backend = OkHttpClient.Builder().addInterceptor { chain ->
            val body = """
                <div class="ch-item locked">
                  <a class="ch-main-anchor" href="/sample-chapter-2/"><span class="chapternum">فصل 2</span></a>
                  <time data-unlock datetime="2090-01-01T00:00:00Z"></time>
                </div>
                <div class="ch-item"><a class="ch-main-anchor" href="/sample-chapter-1/">فصل 1</a></div>
            """.trimIndent()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val source = PublisherSourceFactory().create(backend).single { it.id == "lavascans" }
        val chapters = source.getChapterList("https://lavascans.com/manga/sample/")
        assertEquals(listOf(true, false), chapters.map { it.isLocked })
        assertEquals(listOf(java.time.Instant.parse("2090-01-01T00:00:00Z").toEpochMilli(), null),
            chapters.map { it.unlockAtMillis })
    }

    @Test fun lavaScansReadsAndReusesUnlockTimesFromPublicLockedChapterPages() = runBlocking {
        val work = "/manga/sample/"
        val timed = "/sample-chapter-3/"
        val locked = "/sample-chapter-2/"
        val free = "/sample-chapter-1/"
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val backend = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            requested += path
            val body = when (path) {
                work -> """
                    <div class="ch-item locked"><a class="ch-main-anchor" href="$timed">الفصل 3</a></div>
                    <div class="ch-item locked"><a class="ch-main-anchor" href="$locked">الفصل 2</a></div>
                    <div class="ch-item"><a class="ch-main-anchor" href="$free">الفصل 1</a></div>
                """
                timed -> """
                    <div class="lock-card"><div class="countdown-container"><span id="countdown-timer"></span></div></div>
                    <script>
                        const releaseTime = 3786912000000;
                        function updateCountdown() {
                            document.getElementById('countdown-timer').textContent = releaseTime - Date.now();
                        }
                    </script>
                """
                locked -> """<div class="lock-card"><div class="lock-status">Locked</div></div>"""
                else -> error("Unexpected chapter request $path")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val source = PublisherSourceFactory().create(backend).single { it.id == "lavascans" }
        val chapters = source.getChapterList("https://lavascans.com$work")
        assertEquals(listOf(true, true, false), chapters.map { it.isLocked })
        assertEquals(listOf(3_786_912_000_000L, null, null), chapters.map { it.unlockAtMillis })
        assertEquals(chapters, source.getChapterList("https://lavascans.com$work"))
        assertEquals(mapOf(timed to 1, locked to 1), requested.filterNot { it == work }.groupingBy { it }.eachCount())
    }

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
        val source = PublisherSourceFactory().create(backend).single { it.id == "dilar" }
        val chapters = source.getChapterList("https://dilar.tube/series/42/Work")
        assertEquals(listOf("13", "12", "11"), chapters.map { it.id })
        assertEquals(listOf(true, false, true), chapters.map { it.isLocked })
        assertEquals(java.time.Instant.parse("2090-01-02T00:00:00Z").toEpochMilli(), chapters.first().unlockAtMillis)
        assertEquals(listOf(null, null), chapters.drop(1).map { it.unlockAtMillis })
    }

    @Test fun dilarDoesNotMistakeLazyPreviewForCompleteChapter() = runBlocking {
        val source = PublisherSourceFactory().create(handler {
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
        val dilar = PublisherSourceFactory().create(backend).single { it.id == "dilar" }
        val page = dilar.searchManga(" Not Even Married ", 1)
        assertEquals(listOf("42"), page.items.map { it.id })
        assertTrue(page.hasNextPage)
    }

    @Test fun themesiaReadsTheFullPublicManifestWhenHtmlOnlyMountsTheFirstPage() = runBlocking {
        val host = "https://violetmanga.com"
        val source = PublisherSourceFactory().create(handler {
            """
                <div id="readerarea"><img src="$host/pages/1.jpg"></div>
                <script>ts_reader.run({"is_novel":false,"protected":false,
                    "sources":[{"images":["$host/pages/1.jpg","$host/pages/2.jpg","$host/pages/3.jpg"]}]});</script>
            """.trimIndent()
        }).single { it.id == "violetmanga" }

        val content = source.getChapterContent("$host/test-comic-chapter-1/")
        assertTrue(content.isComplete)
        assertEquals(listOf(0, 1, 2), content.pages.map { it.index })
        assertEquals((1..3).map { "$host/pages/$it.jpg" }, content.pages.map { it.imageUrl })
    }

    @Test fun lectorHubPreservesTheSlotCountForItsLazyPublicReader() = runBlocking {
        val host = "https://lectorhub.j5z.xyz"
        val chapter = "$host/leer/test-comic/capitulo-1"
        val source = PublisherSourceFactory().create(handler {
            """
                <div id="pagesContainer">
                  <div class="reader-page-shell" data-page="1"><img class="reader-page-image" data-src="/pages/1.jpg"></div>
                  <div class="reader-page-shell" data-page="2"><img class="reader-page-image" data-src=""></div>
                  <div class="reader-page-shell" data-page="3"><img class="reader-page-image"></div>
                </div>
            """.trimIndent()
        }).single { it.id == "lectorhub" }

        val content = source.getChapterContent(chapter)
        assertFalse(content.isComplete)
        assertEquals(listOf("$host/pages/1.jpg"), content.pages.map { it.imageUrl })
        assertEquals(2, content.withheldPageCount)
        assertEquals(chapter, (source as RenderedChapterSource).renderedChapterRequest(chapter)?.url)
    }

    @Test fun theImageCatalogueSkipsWorksWithPublishersNovelLabels() = runBlocking {
        val backend = handler { host ->
            when (host) {
                "violetmanga.com" -> """
                    <div class="bsx"><a href="/comics/novel/" title="Novel"><span class="novelabel">Novel</span></a></div>
                    <div class="bsx"><a href="/comics/illustrated/" title="Illustrated"></a></div>
                """
                "azorafly.com" -> """
                    <a href="/series/novel" title="Novel"><img alt="Novel"><span><span>رواية</span></span></a>
                    <a href="/series/illustrated" title="Illustrated"><img alt="Illustrated"></a>
                """
                else -> error(host)
            }
        }
        val sources = PublisherSourceFactory().create(backend).filter { it.id in listOf("violetmanga", "azorafly") }
        for (source in sources) {
            assertEquals(listOf("illustrated"), source.browseManga(1, source.capabilities.defaultSortOrder).items.map { it.id })
        }
    }

    @Test fun violetSearchMatchesPunctuationInTheDisplayedTitleAndRecognizesAnEmptyPage() = runBlocking {
        val terms = mutableListOf<String>()
        val backend = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val term = requireNotNull(request.url.queryParameter("s"))
            terms.add(term)
            val html = if (term == "missing") "<div class='listupd'>Not Found</div>" else
                """<div class="listupd"><div class="bsx"><a title="The Time-limited Extra" href="/comics/extra/"></a></div></div>"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(html.toResponseBody()).build()
        }.build()
        val source = PublisherSourceFactory().create(backend).single { it.id == "violetmanga" }
        assertEquals("extra", source.searchManga("The Time-limited  Extra — Villain’s House", 1).items.single().id)
        assertTrue(source.searchManga("missing", 1).items.isEmpty())
        assertTrue(source.searchManga("—", 1).items.isEmpty())
        assertEquals(listOf("The Time limited Extra Villain s House", "missing"), terms)
    }

    @Test fun begaArchiveListsSeriesAndSkipsChapterAndOffsiteLinks() = runBlocking {
        val source = PublisherSourceFactory().create(handler { host ->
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

    @Test fun migratedCataloguePreservesOldBookmarksAndOnlyAcceptsBothPublisherHosts() = runBlocking {
        val source = PublisherSourceFactory().create(handler { host ->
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

    @Test fun mhScansUsesTheWorkTitleWithoutTheSiteSuffix() = runBlocking {
        val source = PublisherSourceFactory().create(handler {
            """<meta property="og:title" content="Un Guardia - Leer Manhwa en Español | MHScans">
               <div class="comic-hero-v2__titlebar"><h1>Un Guardia</h1></div>"""
        }).single { it.id == "mhscans" }
        assertEquals("Un Guardia", source.getMangaDetails("https://mhscans.com/comics/guardia").title)
    }

    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()
}

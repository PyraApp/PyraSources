package com.pyramanga.tests.procomic

import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.procomic.*
import com.pyramanga.testkit.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcomicTest {
    private fun frame(props: String): String =
        "<script>self.__next_f.push([1,${JsonPrimitive("1:[\"$\",\"\$L2\",null,${Json.parseToJsonElement(props)}]\n")}])</script>"

    @Test fun publicTitleCanLeadToThePublisherGateAndRefreshWithTheCorrectEdition() = runBlocking {
        var allowed = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val body = when {
                path == "/api/public/series/search" -> """{"data":[
                    {"id":74,"title":"Example series","type":"manga","slug":"example","isBlockedSeries":true,
                     "description":"not available","coverImage":"https://example.test/hidden.png",
                     "metadata":{"viewStatus":"public","safeBrowsingBlocked":true}},
                    {"id":75,"title":"Example private","type":"manga","slug":"private","isBlockedSeries":true,
                     "metadata":{"viewStatus":"private","safeBrowsingBlocked":true}},
                    {"id":76,"title":"Unrelated","type":"manga","slug":"other","isBlockedSeries":true,
                     "metadata":{"viewStatus":"public","safeBrowsingBlocked":true}}],"meta":{"pages":1}}"""
                request.url.host == "procomic.pro" -> """<a href="https://procomic.net$path">Moved</a>"""
                path == "/ar/example-74" || path == "/en/example-74" -> frame(
                    """{"series":{"id":74,"title":"Example series","type":"manga","description":"Visible",
                        "metadata":{"safeBrowsingBlocked":${!allowed}}},"blocked":false}""")
                path == "/api/public/manga/74/chapters" -> {
                    assertTrue(allowed)
                    assertEquals("procomic.net", request.url.host)
                    """{"total":1,"data":[{"id":22,"content_id":74,"chapter_number":"1","language":"AR"}]}"""
                }
                else -> error("Unexpected request $path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val source = ProComicSource(client)
        val link = "https://procomic.net/en/example-74"
        val listing = source.searchManga("example", 1).items.single()
        assertEquals("https://procomic.net/ar/example-74", listing.url)
        assertTrue(listing.coverUrl.isBlank() && listing.description.isBlank() && listing.isAdult)
        val failure = runCatching { source.getMangaDetails(link) }.exceptionOrNull() as SourceException
        assertEquals(SourceErrorKind.LOCKED, failure.kind)
        assertEquals(listing.url, failure.detail)
        allowed = true
        assertEquals("Visible", source.getMangaDetails(link).description)
        assertEquals("ar", source.searchManga("example", 1).items.single().contentLanguage)
        assertTrue(ProComicSource(client, "en").searchManga("example", 1).items.isEmpty())
        assertEquals("https://procomic.net/ar/chapter/example-1-22",
            source.getChapterList("https://procomic.net/en/series/example-74").single().url)
        assertTrue(runCatching { source.getChapterContent("https://procomic.net/en/chapter/example-1-22") }.isFailure)
        assertTrue(runCatching { source.getMangaDetails("https://procomic.net/admin/example-74") }.isFailure)
    }
    @Test fun publicHeadingAndNavigationDoNotGrantArtworkOrChapterAccess() = runBlocking {
        var adultGate = false
        var prompt = ""
        var safeBrowsing = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/ar/example-74" -> "<main><h1>Public title</h1><a href='/ar/chapter/example-1-22'>Read</a>$prompt</main>" +
                    frame("""{"series":{"id":74,"type":"manga","title":"Hidden","is_sensitive_image":true,
                        "thumbnail":"https://private.test/art","description":"Hidden",
                        "metadata":{"viewStatus":"public","safeBrowsingEnabled":$safeBrowsing,"safeBrowsingBlocked":true}},
                        "blocked":true,"adultGate":$adultGate}""")
                "/api/public/manga/74/chapters" ->
                    """{"total":1,"data":[{"id":22,"content_id":74,"chapter_number":"1","language":"AR","lockedByCoins":true}]}"""
                "/ar/chapter/example-1-22" -> frame("""{"chapterId":22,"options":{"coins":5}}""")
                else -> error("Unexpected request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val source = ProComicSource(client)
        val url = "https://procomic.net/en/example-74"
        val work = source.getMangaDetails(url)
        assertEquals("Public title", work.title)
        assertTrue(work.isAdult && work.coverUrl.isBlank() && work.description.isBlank())
        val chapter = source.getChapterList(url).single()
        assertTrue(chapter.isLocked)
        assertEquals(SourceErrorKind.LOCKED,
            (runCatching { source.getChapterContent(chapter.url) }.exceptionOrNull() as SourceException).kind)
        suspend fun denied() = assertEquals(SourceErrorKind.LOCKED,
            (runCatching { source.getMangaDetails(url) }.exceptionOrNull() as SourceException).kind)
        val background = "<img alt='Public title' class='object-cover blur-xl' src='https://example.test/bg'>"
        val poster = "<img alt='Public title' class='aspect-[2/3] w-full object-cover' src='/public/cover.jpg'>"
        prompt = background + "<div hidden>$poster</div>" + poster.replace("Public title", "Other work")
        assertTrue(source.getMangaDetails(url).coverUrl.isBlank())
        prompt = "<section class='min-[720px]:supports-[backdrop-filter]:backdrop-blur-sm'>$background$poster</section>"
        assertEquals("https://procomic.net/public/cover.jpg", source.getMangaDetails(url).coverUrl)
        adultGate = true
        denied()
        adultGate = false
        prompt = "<a href='/login'>Login</a>"
        denied()
        prompt = ""
        safeBrowsing = true
        denied()
    }
    @Test fun accountGateRequiresAnAuthorizedWorkResponse() = runBlocking {
        var gated = true
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = frame("""{"series":{"id":51,"title":"Example","type":"manga"},"blocked":$gated,"adultGate":$gated}""")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val source = ProComicSource(client)
        val url = "https://procomic.net/ar/example-51"
        val failure = runCatching { source.getMangaDetails(url) }.exceptionOrNull() as SourceException
        assertEquals(SourceErrorKind.LOCKED, failure.kind)
        gated = false
        source.clearTransientCache()
        assertEquals(url, source.getMangaDetails(url).url)
    }
    @Test fun movedWorkKeepsItsOwnSessionAndOnlyReportsFinalTimedLocks() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when {
                request.url.host == "procomic.pro" -> """<a href="https://procomic.net/ar/example-51">Moved</a>"""
                request.url.encodedPath == "/ar/example-51" -> frame("""{"series":{"id":51,"title":"Example","type":"manga"}}""")
                else -> """{"total":5,"data":[
                    {"id":5,"content_id":51,"chapter_number":"5","language":"AR","lockedByCoins":true,
                        "metadata":{"lockDurationStart":"2026-12-29T07:16:56.325Z","lockDurationHours":"336","stagedLockStage":1}},
                    {"id":4,"content_id":51,"chapter_number":"4","language":"AR","lockedByCoins":true,
                        "metadata":{"lockDurationStart":"2026-12-21T04:43:23.577Z","lockDurationHours":"720","stagedLockStage":2}},
                    {"id":3,"content_id":51,"chapter_number":"3","language":"AR","lockedByCoins":true,"isPurchased":true},
                    {"id":2,"content_id":51,"chapter_number":"2","language":"AR","lockedForever":true,"unlockAt":2000000000},
                    {"id":1,"content_id":51,"chapter_number":"1","language":"AR","lockedByCoins":true,"published_at":"2026-12-29T07:16:56Z",
                        "metadata":{"lockDurationHours":"336"}}]}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val chapters = ProComicSource(client).getChapterList("https://procomic.pro/ar/example-51/")
        assertTrue(chapters.all { it.url.startsWith("https://procomic.net/ar/chapter/") })
        assertEquals(listOf(true,true,false,true,true), chapters.map { it.isLocked })
        assertEquals(listOf(null,java.time.Instant.parse("2027-01-20T04:43:23.577Z").toEpochMilli(),null,null,null),
            chapters.map { it.unlockAtMillis })
    }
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
                "/api/public/content/latest-updates" -> when (request.url.queryParameter("page")) {
                    "1" -> """{"data":[
                        {"mangaId":51,"mangaSlug":"public-series","mangaTitle":"Public series","type":"manhua",
                         "chapters":[{"language":"AR","publishedAt":"2026-12-06T14:00:00Z"}]},
                        {"mangaId":52,"mangaSlug":"some-novel","mangaTitle":"Some novel","type":"novel",
                         "chapters":[{"language":"AR","publishedAt":"2026-12-06T14:15:00Z"}]},
                        {"mangaId":53,"mangaSlug":"en-only","mangaTitle":"English only","type":"manga",
                         "chapters":[{"language":"EN","publishedAt":"2026-12-06T14:05:00Z"}]}],"meta":{"hasMore":true}}"""
                    "2" -> """{"data":[{"mangaId":54,"mangaSlug":"other","mangaTitle":"Other series","type":"manhua",
                         "chapters":[{"language":"AR","publishedAt":"2026-12-05T14:00:00Z"}]}],"meta":{"hasMore":false}}"""
                    else -> error("Unexpected page")
                }
                "/ar/public-series-51" -> frame("""{"series":{"id":51,"title":"Public series","type":"manhua"}}""")
                "/en/public-series-51" -> frame("""{"series":{"id":51,"title":"Public series","type":"manhua"}}""")
                "/api/public/manhua/51/chapters" -> when (request.url.queryParameter("page")) {
                    "1" -> """{"total":3,"data":[{"id":103,"content_id":51,"chapter_number":"2","language":"AR","lockedByCoins":true}]}"""
                    "2" -> """{"total":3,"data":[{"id":105,"content_id":51,"chapter_number":"1","language":"EN"},
                        {"id":102,"content_id":51,"chapter_number":"1","language":"AR"}]}"""
                    else -> error("Unexpected ProComic chapter page")
                }
                "/ar/chapter/public-series-1-102" -> frame("""{"chapterId":102,"images":[
                    "https://cdn2.procomic.pro/chapter/page-1.avif",
                    {"desktop":"","mobile":"https://cdn2.procomic.pro/chapter/page-2.webp"},
                    {}],"appImages":[{}, {}, {"desktop":"https://app.procomic.pro/chapter/page-3.webp"}],
                    "protectionV2":{"publicImageCount":3},"deferredMedia":null}""")
                "/ar/chapter/public-series-2-103" -> frame("""{"chapterId":103,"options":{"coins":5}}""")
                "/ar/chapter/public-series-3-104" -> frame("""{"chapterId":104,
                    "images":["https://cdn2.procomic.pro/chapter/preview.avif"],
                    "protectionV2":{"publicImageCount":1},"deferredMedia":{"splitIndex":1}}""")
                "/ar/chapter/public-series-5-107" -> frame("""{"chapterId":107,
                    "images":["https://cdn2.procomic.pro/chapter/page-1.webp",null,null],
                    "protectionV2":{"publicImageCount":1},"deferredMedia":{"splitIndex":1}}""")
                "/ar/chapter/public-series-4-106" -> frame("""{"chapterId":106,
                    "images":["https://cdn2.procomic.pro/chapter/page-1.webp",null,"https://cdn2.procomic.pro/chapter/page-3.webp"]}""")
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
        val shortLayout = checkNotNull(source.renderedChapterRequest(chapters.last().url))
        assertTrue(shortLayout.imageSelector.contains("n+3"))
        assertEquals(chapters.last().url, shortLayout.url)
        assertEquals(listOf(0, 1, 2), free.pages.map { it.index })
        assertEquals(listOf(
            "https://cdn2.procomic.pro/chapter/page-1.avif",
            "https://cdn2.procomic.pro/chapter/page-2.webp",
            "https://app.procomic.pro/chapter/page-3.webp"
        ), free.pages.map { it.imageUrl })
        assertTrue(free.pages.all { it.headers["Referer"] == "${source.baseUrl}/" })
        val failure = runCatching { source.getChapterContent(chapters.first().url) }.exceptionOrNull()
        assertEquals(SourceErrorKind.LOCKED, (failure as? SourceException)?.kind)
        val deferred = "${source.baseUrl}/ar/chapter/public-series-3-104"
        val partial = runCatching { source.getChapterContent(deferred) }.exceptionOrNull()
        assertEquals(SourceErrorKind.STRUCTURE_CHANGED, (partial as? SourceException)?.kind)
        val request = checkNotNull(source.renderedChapterRequest(deferred))
        assertEquals(deferred, request.url)
        assertTrue(request.imageSelector.contains("data-reader-image-row"))
        assertTrue(request.imageSelector.contains(":last-child"))
        assertTrue(request.imageSelector.contains("[data-reader-image-row] ~ div:not([data-reader-image-row]) canvas"))
        assertTrue(request.imageSelector.length <= 512)
        assertEquals(null, source.renderedChapterRequest("https://invalid.example/ar/chapter/public-series-3-104"))
        val delayed = "${source.baseUrl}/ar/chapter/public-series-5-107"
        assertEquals(3, source.getChapterContent(delayed).withheldPageCount)
        assertTrue(checkNotNull(source.renderedChapterRequest(delayed)).imageSelector.contains("n+3"))
        assertTrue(checkNotNull(source.renderedChapterRequest(deferred)).imageSelector.contains("n+2"))
        assertEquals(null, source.renderedChapterRequest(chapters.first().url))
        val incomplete = source.getChapterContent("${source.baseUrl}/ar/chapter/public-series-4-106")
        assertEquals(1, incomplete.withheldPageCount)
        assertEquals(listOf(0, 2), incomplete.pages.map { it.index })

        val english = ProComicSource(client, "en")
        val englishWork = english.searchManga("Public series", 1).items.single()
        assertEquals("en", englishWork.contentLanguage)
        assertEquals("procomic-en", englishWork.sourceId)
        assertEquals(listOf("AR"), chapters.map { it.language.uppercase() }.distinct())
        assertEquals("https://procomic.pro/en/chapter/public-series-1-105", english.getChapterList(englishWork.url).single().url)
        assertEquals(listOf("51"), source.browseManga(1, MangaSortOrder.LATEST, null).items.map { it.id })
        assertEquals(listOf("53"), english.browseManga(1, MangaSortOrder.LATEST, null).items.map { it.id })
        val next = source.browseManga(2, MangaSortOrder.LATEST, null)
        assertEquals(listOf("54"), next.items.map { it.id })
        assertFalse(next.hasNextPage)
    }
    @Test fun homepageShelvesKeepPublisherOrderAndUseTheSelectedLanguage() = runBlocking {
        val homeRequests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/ar", "/en" -> {
                    homeRequests.incrementAndGet()
                    frame("""{"popular":[
                        {"id":51,"slug":"first","title":"First","type":"manhua"},
                        {"id":52,"slug":"second","title":"Second","type":"manhwa"},
                        {"id":53,"slug":"novel","title":"Novel","type":"novel"},
                        {"id":54,"slug":"blocked","title":"Blocked","type":"manga","isBlockedSeries":true},
                        {"id":51,"slug":"first","title":"First","type":"manhua"}
                        ],"initialRecentlyAdded":[
                        {"id":52,"slug":"second","title":"Second","type":"manhwa"},
                        {"id":51,"slug":"first","title":"First","type":"manhua"}]}""")
                }
                "/api/public/manhua/51/chapters" ->
                    """{"total":2,"data":[{"id":10,"content_id":51,"language":"EN"},{"id":11,"content_id":51,"language":"AR"}]}"""
                "/api/public/manhwa/52/chapters" ->
                    """{"total":1,"data":[{"id":20,"content_id":52,"language":"AR"}]}"""
                else -> error("Unexpected ProComic request: ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val arabic = ProComicSource(client)
        val popular = arabic.browseManga(1, MangaSortOrder.POPULAR)
        assertEquals(listOf("51", "52"), popular.items.map { it.id })
        assertFalse(popular.hasNextPage)
        val newest = arabic.browseManga(1, MangaSortOrder.NEWEST)
        assertEquals(listOf("52", "51"), newest.items.map { it.id })
        assertTrue(arabic.browseManga(2, MangaSortOrder.POPULAR).items.isEmpty())
        assertEquals(1, homeRequests.get())

        val english = ProComicSource(client, "en").browseManga(1, MangaSortOrder.NEWEST)
        assertEquals("https://procomic.pro/en/first-51", english.items.single().url)
        assertEquals("procomic-en", english.items.single().sourceId)
    }
}

package com.pyramanga.app.data.remote.sources

import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.ChapterContent
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.model.Paginated
import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.SourceException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

internal fun publishedHtmlCatalogues(client: OkHttpClient): List<MangaSource> = listOf(LavaScansSource(client)) + listOf(
    themesia("athreascans", "Athrea Scans", "https://athreascans.com", "en"),
    themesia("arenascans", "Arena Scans", "https://arenascan.com", "en"),
    themesia("violetmanga", "Violet Scans", "https://violetmanga.com", "en", archive = "comics"),
    themesia("en-thunderscans", "ThunderScans EN", "https://en-thunderscans.com", "en", archive = "comics"),
    themesia("kingodshojo", "King of Shojo", "https://kingofshojo.com", "en"),
    themesia("rokaricomics", "Rokari Comics", "https://rokaricomics.com", "en",
        chapterLinks = "#chapterlist li, .eplister li, .bxcl li",
        chapterLock = ".locked, .premium, [data-locked=true], .chbox > .text-gold"),
    themesia("legionscans", "Legion Scans", "https://legionscans.com", "es", archive = "wp/manga", wordpress = "wp/"),
    themesia("bokugents", "Bokugen Translation", "https://bokugents.com", "es"),
    madara("3asq", "Manga 3asq", "https://3asq.online", "ar", ajaxChapters = true),
    madara("mangalik", "MangaLik", "https://mangaleknet.com", "ar", previousHost = "mangalik.net", latestOnHome = true),
    madara("hizomanga", "Hizo Manga", "https://hizomanga.net", "ar", workPath = "content"),
    madara("begatranslation", "BegaTranslation", "https://begatranslation.com", "es", workPath = "series", ajaxChapters = true),
    ezSeries("ezmanga", "EzManga", "https://ezmanga.org"),
    ezSeries("qimanga", "Qi Manga", "https://qimanga.com"),
    ikenSeries("azorafly", "Azora Manga", "https://azorafly.com", "ar"),
    ikenSeries("vortexscans", "Vortex Scans", "https://vortexscans.org", "en"),
    ikenSeries("hivetoons", "HiveToons", "https://hivetoons.org", "en"),
    HtmlCatalogue(
        id = "kuramanga", name = "KuraManga", url = "https://kuramanga.com", language = "en", workPath = "",
        browse = { page, _ -> "/?page=$page" }, search = null,
        cards = ".update-row:has(a.update-series-link)", chapters = ".chapter-list .chapter-item a[href]",
        pages = "#chapterImages img", title = "h1.manga-title", synopsis = ".summary-inner, .mp-synopsis",
        sorts = listOf(LATEST), next = "a[data-lu-next]:not(.is-disabled)"
    ),
    HtmlCatalogue(
        id = "lectorhub", name = "LectorHub", url = "https://lectorhub.j5z.xyz", language = "es", workPath = "manga",
        browse = { _, _ -> "/" }, search = null,
        cards = "a[href*='/manga/']:has(img[alt])",
        chapters = "a[href^='/leer/']:not(.manga-primary-action)", pages = "#pagesContainer img.reader-page-image",
        synopsis = ".manga-summary-card p", next = "a[rel=next]",
        readerDom = "#pagesContainer .reader-page-shell[data-page]",
        chapterLock = "[data-locked=1], [data-locked=true], [data-vip-only=1]", hasLockedChapters = true, imageReferer = true
    ),
    HtmlCatalogue(
        id = "mhscans", name = "MHScans", url = "https://mhscans.com", language = "es", workPath = "comics",
        browse = { page, sort -> "/library?page=$page&sort=${if (sort == POPULAR) "views" else "updated"}" },
        search = { page, query -> "/library?page=$page&q=$query" }, cards = ".lib-grid > a[href^='/comics/']",
        chapters = "a[href^='/leer/'][data-chapter-num]", chapterTitle = "[data-cl-title]",
        pages = "img.page-img", sorts = listOf(LATEST, POPULAR),
        title = ".comic-hero-v2__titlebar h1, .comic-hero h1", cover = ".comic-hero__cover img, .comic-hero-v2__cover img", synopsis = "#comic-description",
        next = "nav.lib-pagination a[aria-label=Siguiente]", hasLockedChapters = true,
        chapterDocument = { url, page -> "$url/chapters?page=$page" },
        chapterPageCountHeader = "X-Pages"
    ),
    HtmlCatalogue(
        id = "mangarawjp", name = "MangaRawJP", url = "https://mangarawjp.net", language = "ja", workPath = "manga",
        browse = { page, sort -> "/list-manga/$page?order_by=${if (sort == POPULAR) "views" else "lastest"}" },
        search = { page, query -> "/list-manga/$page?order_by=lastest&search=$query" },
        cards = ".original .unit", chapters = ".m-list li.item a[href], a[href*='/read/']:has(.chapter-number)",
        chapterTitle = "span", pages = ".ImageGallery img[data-original]",
        sorts = listOf(LATEST, POPULAR), title = ".manga-detail h1, h1",
        cover = ".manga-detail .poster img", synopsis = ".manga-detail .description"
    ),
    HtmlCatalogue(
        id = "weloma", name = "WeLoMa", url = "https://weloma.net", language = "ja", workPath = "m",
        browse = { _, _ -> "/" }, search = null, cards = ".series-title a[href^='/m/']",
        chapters = ".at-series a[href^='/c/']", chapterTitle = ".chapter-title, b, strong",
        pages = "#chapter-images img[data-img]", title = "h3[data-enc], h1",
        cover = ".series img, .cover img", synopsis = ".summary", next = "a[rel=next]", encodedTitle = true, encodedImages = true
    )
).map { HtmlCatalogueSource(client, it) } + listOf(MangaBatSource(client), OnmaSource(client), RocksMangaSource(client))

private class LavaScansSource(client: OkHttpClient) : HtmlCatalogueSource(client,
    themesia("lavascans", "Lava Scans", "https://lavascans.com", "ar", chapterLinks = "a.ch-main-anchor",
        cover = ".lh-cover img, .lh-thumb img", pages = "#readerarea img", chapterLock = ".locked",
        cards = ".card-v-inner, .legend-inner, .sres-card, .bsx")
) {
    private data class ChapterSchedule(val unlockAt: Long?, val expiresAt: Long)
    private val chapterSchedules = LinkedHashMap<String, ChapterSchedule>(32, .75f, true)
    private val chapterRequests = Semaphore(4)

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val chapters = super.getChapterList(mangaUrlOrId)
        val locked = chapters.filter { it.isLocked && it.unlockAtMillis == null }
        if (locked.isEmpty()) return chapters
        val deadlines = coroutineScope {
            locked.map { chapter -> async { chapter.id to fetchChapterDeadline(chapter.url) } }.awaitAll().toMap()
        }
        return chapters.map { chapter ->
            deadlines[chapter.id]?.let { chapter.copy(unlockAtMillis = it) } ?: chapter
        }
    }

    private suspend fun fetchChapterDeadline(url: String): Long? = chapterRequests.withPermit {
        val previous = synchronized(chapterSchedules) { chapterSchedules[url] }
        if (previous != null && previous.expiresAt > System.currentTimeMillis()) return@withPermit previous.unlockAt
        val schedule = try {
            withTimeoutOrNull(6_000L) {
                val document = fetchDocument(url)
                val hasCountdown = document.selectFirst(".lock-card .countdown-container #countdown-timer") != null
                val unlockAt = if (hasCountdown) document.select("script").firstNotNullOfOrNull { script ->
                    val content = script.data()
                    if ("updateCountdown" in content && "countdown-timer" in content)
                        RELEASE_TIME.find(content)?.groupValues?.get(1)?.toLongOrNull()
                    else null
                } else null
                if (hasCountdown && unlockAt == null) return@withTimeoutOrNull null
                val now = System.currentTimeMillis()
                ChapterSchedule(unlockAt, minOf(now + 300_000L, unlockAt?.takeIf { it > now } ?: Long.MAX_VALUE))
            }
        } catch (_: SourceException) {
            null
        }
        if (schedule == null) return@withPermit previous?.unlockAt
        synchronized(chapterSchedules) {
            chapterSchedules[url] = schedule
            if (chapterSchedules.size > 512) chapterSchedules.remove(chapterSchedules.keys.first())
        }
        schedule.unlockAt
    }

    private companion object {
        val RELEASE_TIME = Regex("""(?m)^\s*const releaseTime\s*=\s*(\d{13})\s*;""")
    }
}

private class RocksMangaSource(client: OkHttpClient) : HtmlCatalogueSource(client, HtmlCatalogue(
    id = "rocksmanga", name = "Rocks Manga", url = "https://rocksmanga.com", language = "ar", workPath = "manga",
    browse = { page, _ -> "/browse?page=$page" }, search = { page, query -> "/browse?page=$page&search=$query" },
    cards = ".catalog-grid-compact a.poster[href^='/manga/']", chapters = "a.chapter-row-link[href]",
    pages = ".reader-area img.page-img.reader-page[data-page]", chapterTitle = ".chapter-title-text",
    title = ".manga-detail h1", cover = ".manga-detail .poster img", imageReferer = true
)) {
    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = chapterUrlOrId.toHttpUrlOrNull()?.takeIf { link ->
            link.isHttps && link.host == "rocksmanga.com" && link.port == 443 &&
                link.username.isEmpty() && link.password.isEmpty() && link.pathSegments.size == 4 &&
                link.pathSegments[0] == "manga" && link.pathSegments[2] == "chapter"
        }?.toString() ?: throw structureChanged("Invalid Rocks Manga chapter address")
        val document = fetchDocument(url)
        // The server HTML mounts only the first two pages and gives the browser the entire list in its reader state.
        val readerState = document.select("script").mapNotNull { script ->
            val code = script.data().trim().trimEnd(';')
            if (!code.startsWith("self.__next_f.push(") || !code.endsWith(')')) return@mapNotNull null
            val payload = parseArray(code.removePrefix("self.__next_f.push(").dropLast(1))
            (payload?.getOrNull(1) as? JsonPrimitive)?.content
        }.joinToString("")
        val chapter = readerState.lineSequence().filter { "\"page_sources\"" in it }.firstNotNullOfOrNull { line ->
            parseArray(line.substringAfter(':'))?.filterIsInstance<JsonObject>()?.firstNotNullOfOrNull { it.obj("chapter") }
        } ?: throw structureChanged("Rocks Manga reader state not found")
        val images = chapter.arr("pages").map { entry ->
            val path = (entry as? JsonPrimitive)?.content.orEmpty()
            imageOrigin.resolve(path)?.takeIf { link ->
                link.isHttps && link.host == imageOrigin.host && link.port == 443 &&
                    link.encodedPath.startsWith("/storage/chapters/")
            }?.toString().orEmpty()
        }
        if (images.isEmpty()) throw structureChanged("Rocks Manga reader pages not available")
        val headers = imageRequestHeaders(url)
        val pages = images.mapIndexedNotNull { index, image -> image.takeIf(String::isNotBlank)?.let { Page(index, url, it, headers) } }
        return ChapterContent(pages, images.size - pages.size, url)
    }

    private fun parseArray(payload: String): JsonArray? =
        runCatching { Json.parseToJsonElement(payload) as? JsonArray }.getOrNull()

    private companion object {
        val imageOrigin = "https://api.rocksmanga.com/".toHttpUrl()
    }
}

private class OnmaSource(client: OkHttpClient) : HtmlCatalogueSource(client, HtmlCatalogue(
    id = "onma", name = "Onma", url = "https://onma.me", language = "ar", workPath = "manga",
    browse = { page, _ -> "/manga-list?page=$page" }, search = { _, query -> "/search?query=$query" },
    cards = ".chapter-image a.thumbnail[href]", chapters = "ul.chapters .chapter-title-rtl a[href]",
    pages = "#all img.img-responsive[data-src]", title = ".panel-default > .panel-heading",
    cover = ".panel-body img.img-responsive", imageReferer = true
)) {
    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        require(page > 0)
        if (page > 1 || query.isBlank()) return Paginated(emptyList(), page, false)
        val body = fetchText("/search?query=${encodeQueryParam(query)}", mapOf("X-Requested-With" to "XMLHttpRequest"))
        val suggestions = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?.takeIf { "suggestions" in it } ?: throw structureChanged("Onma search suggestions not found")
        val works = suggestions.arr("suggestions").filterIsInstance<JsonObject>().mapNotNull { suggestion ->
            val key = suggestion.str("data").takeIf { it.matches(workKeyPattern) } ?: return@mapNotNull null
            val title = suggestion.str("value").trim().takeIf(String::isNotBlank) ?: return@mapNotNull null
            Manga(key, id, title, "", workUrl(key), contentLanguage = "ar")
        }.distinctBy(Manga::id)
        return Paginated(works, page, false)
    }

    private companion object {
        val workKeyPattern = Regex("[A-Za-z0-9_+.-]*[A-Za-z0-9][A-Za-z0-9_+.-]*")
    }
}

private fun themesia(
    id: String,
    name: String,
    url: String,
    language: String,
    archive: String = "manga",
    wordpress: String = "",
    chapterLinks: String = "#chapterlist li a[href], .eplister li a[href], .bxcl li a[href]",
    cover: String = ".thumb img, .infobox img",
    pages: String = "#readerarea img:not([src*=logo]), .reader-area img:not([src*=logo])",
    chapterLock: String = ".locked, .is-locked, .premium, [data-locked=true]",
    cards: String = ".bsx, .bixbox .utao, .listupd .bs, .page-item-detail"
) = HtmlCatalogue(
    id, name, url, language, archive,
    browse = { page, sort -> "/$archive/?order=${if (sort == POPULAR) "popular" else "update"}&page=$page" },
    search = { page, query -> "/${wordpress}?s=$query&post_type=wp-manga&paged=$page" },
    cards = cards,
    chapters = chapterLinks, pages = pages, sorts = listOf(LATEST, POPULAR),
    title = "h1.entry-title, h1.lh-title, h1", cover = cover,
    synopsis = ".entry-content[itemprop=description], .lh-synopsis, .desc", readerDom = pages,
    chapterLock = chapterLock, hasLockedChapters = true, readerState = true
)

private fun madara(
    id: String, name: String, url: String, language: String, workPath: String = "manga", ajaxChapters: Boolean = false,
    previousHost: String? = null, latestOnHome: Boolean = false
) = HtmlCatalogue(
    id, name, url, language, workPath,
    previousHost = previousHost,
    browse = { page, sort ->
        val suffix = if (page > 1) "page/$page/" else ""
        if (latestOnHome && sort == LATEST) "/$suffix"
        else "/manga/$suffix?m_orderby=${if (sort == POPULAR) "views" else "latest"}"
    },
    search = { page, query -> "/${if (page > 1) "page/$page/" else ""}?s=$query&post_type=wp-manga" },
    cards = ".page-item-detail, .c-tabs-item__content, .bsx, .manga-item", chapters = "li.wp-manga-chapter a[href]",
    pages = ".reading-content .page-break img, .reading-content img.wp-manga-chapter-img",
    sorts = listOf(LATEST, POPULAR),
    title = if (id == "mangalik") ".post-title h1" else ".post-title h1, .post-title h3, .manga-title h2, h1",
    cover = ".summary_image img",
    synopsis = ".description-summary .summary__content, .summary__content", hasLockedChapters = true,
    chapterDocument = if (ajaxChapters) { work, page -> "${work.trimEnd('/')}/ajax/chapters/?t=$page" } else null,
    chapterForm = if (ajaxChapters) { _ -> emptyMap() } else null,
    chapterPageNumber = if (ajaxChapters) ".pagination a[data-page]" else null
)

private fun ezSeries(id: String, name: String, url: String) = HtmlCatalogue(
    id, name, url, "en", "series",
    browse = { page, _ -> "/series?page=$page" }, search = null,
    cards = ".sg-grid a.bc", chapters = ".cl-list a.cl-row", pages = ".r-strip img.r-page-img",
    title = "h1.series-title", cover = ".cover-img, .cover-col img", synopsis = ".series-synopsis",
    next = "a[rel=next], a[aria-label='Next page']",
    chapterLock = ".cl-price, .cl-locked, [data-locked=true]", hasLockedChapters = true
)

private fun ikenSeries(id: String, name: String, url: String, language: String) = HtmlCatalogue(
    id, name, url, language, "series",
    browse = { page, _ -> "/series?page=$page" }, search = null,
    cards = "a[href^='/series/']:has(img[alt])",
    chapters = "a[href^='/series/'][href*='/chapter-']:has(img[alt])",
    chapterTitle = "span.font-semibold, span.font-medium, p.font-semibold",
    pages = "img[data-reader-page-image], .comic-images-wrapper figure img",
    next = "a[rel=next], a[aria-label='Next page']",
    novelLabel = "span:matchesOwn((?i)^\\s*(?:novel|رواية)\\s*$)",
    // Azora also uses an unlabeled padlock over the thumbnail of paid releases.
    chapterLock = ".locked, [data-locked=true], [data-premium=true], svg path[d^='M12 1.5a5.25']", hasLockedChapters = true
)

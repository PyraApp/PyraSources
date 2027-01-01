package com.pyramanga.app.domain.source.kit

import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.ChapterContent
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.model.Paginated
import com.pyramanga.app.domain.model.SourceType
import com.pyramanga.app.domain.source.PageAccess
import com.pyramanga.app.domain.source.RenderedChapterRequest
import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceCapabilities
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.Instant
import java.util.Base64

class HtmlCatalogue(
    val id: String,
    val name: String,
    val url: String,
    val language: String,
    val workPath: String,
    val browse: (Int, MangaSortOrder) -> String,
    val search: ((Int, String) -> String)?,
    val cards: String,
    val chapters: String,
    val pages: String,
    val sorts: List<MangaSortOrder> = listOf(MangaSortOrder.DEFAULT),
    val chapterTitle: String = ".chapternum, .ch-num, .cl-num, .ch-title",
    val title: String = "h1",
    val cover: String = "",
    val synopsis: String = "",
    val next: String = "a[rel=next], a.next, .pagination a[aria-label=Next]",
    val readerDom: String? = null,
    val documentBoundImagePath: String? = null,
    val browserCatalogue: Boolean = false,
    val chapterDocument: ((String, Int) -> String)? = null,
    val chapterPageNumber: String? = null,
    val chapterPageCountHeader: String? = null,
    val chapterForm: ((Int) -> Map<String, String>)? = null,
    val chapterLock: String = ".locked, .premium, [data-locked=true]",
    val hasLockedChapters: Boolean = false,
    val novelLabel: String? = null,
    val imageReferer: Boolean = false,
    val readerState: Boolean = false,
    val encodedTitle: Boolean = false,
    val encodedImages: Boolean = false,
    val previousHost: String? = null
)

/** Shared parser for server-rendered catalogues. Each entry defines its own known page structure. */
open class HtmlCatalogueSource(
    client: OkHttpClient,
    protected val site: HtmlCatalogue
) : HttpMangaSource(client), RenderedChapterSource {
    override val id = site.id
    override val name = site.name
    override val baseUrl = site.url
    override val lang = listOf(site.language)
    override val type = SourceType.HTML
    override val capabilities = SourceCapabilities(site.sorts, site.search != null, false, PageAccess.FULL,
        hasLockedChapters = site.hasLockedChapters)
    private val base = baseUrl.toHttpUrl()
    override fun catalogueLayout(): Array<String>? {
        if (!site.browserCatalogue) return null
        val roots = listOf(site.cards, site.title, site.cover, site.synopsis, site.next, READER_LOCK,
            ".lock-card, .no-results, .not-found, .empty-state, .novel-reader-content",
            "#chapterlist, .eplister, .bxcl, .wp-manga-chapter, .ch-main-anchor, .listing-chapters_wrap",
            ".pagination, #readerarea, .reader-area, .reading-content, .post-title, .manga-title",
            ".tab-thumb, .item-thumb, .tab-summary, .series-card, .series-title, .manga-list, .list-chapter, .chapter-list")
        return arrayOf("catalogue", roots.filter(String::isNotBlank).joinToString(", "), site.chapters,
            if (site.chapterDocument != null) ".listing-chapters_wrap, #manga-chapters-holder" else "")
    }

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(page > 0 && sortOrder in capabilities.sortOrders && genreId == null)
        return parseCatalogue(fetchDocument(site.browse(page, sortOrder)), page, searching = false)
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        require(page > 0)
        // Violet indexes words, even when its displayed title joins them with punctuation.
        val searchTerm = if (id == "violetmanga") query.replace(VIOLET_SEPARATORS, " ").trim() else query
        if (searchTerm.isBlank()) return Paginated(emptyList(), page, false)
        val path = site.search?.invoke(page, encodeQueryParam(searchTerm)) ?: return Paginated(emptyList(), page, false)
        return parseCatalogue(fetchDocument(path), page, searching = true)
    }

    private fun parseCatalogue(document: Document, page: Int, searching: Boolean): Paginated<Manga> {
        val selected = document.select(site.cards)
        val works = selected.mapNotNull { element ->
            if (element.`is`(".page-item-detail.text") || element.selectFirst(".page-item-detail.text") != null) return@mapNotNull null
            val link = if (element.`is`("a[href]")) element else element.select("a[href]").firstOrNull { workKey(it.absUrl("href")) != null }
                ?: return@mapNotNull null
            val url = link.absUrl("href")
            val key = workKey(url) ?: return@mapNotNull null
            val image = element.selectFirst("img") ?: element.parent()?.selectFirst("img")
            val title = firstText(link.attr("aria-label"), link.attr("title"), image?.attr("alt"),
                element.selectFirst("h2, h3, .title")?.text(), link.text(),
                // The cover and the title are often two links to the same work.
                element.select("a[href]").filter { it !== link && it.absUrl("href") == url }.firstNotNullOfOrNull { firstText(it.attr("title"), it.text()).takeIf(String::isNotBlank) })
            if (title.isBlank() || element.selectFirst(NOVEL_LABELS) != null ||
                site.novelLabel?.let(element::selectFirst) != null) return@mapNotNull null
            Manga(key, id, title, firstText(image?.sourceImage(), element.backgroundImage()), url, contentLanguage = site.language)
        }.distinctBy(Manga::id)
        if (works.isEmpty() && (!searching || !knownEmptySearch(document))) throw structureChanged("Catalogue cards not found")
        return Paginated(works, page, works.isNotEmpty() && document.selectFirst(site.next) != null)
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val url = workUrl(mangaUrlOrId)
        val document = fetchDocumentReusingRecent(url)
        val titleElement = document.selectFirst(site.title)
        val embeddedTitle = if (site.encodedTitle) titleElement?.attr("data-enc")?.takeIf(String::isNotBlank)?.let { encoded ->
            encoded.decodeVisibleBase64()
        } else null
        val title = firstText(titleElement?.ownText(), titleElement?.text(), embeddedTitle,
            document.selectFirst("meta[property=og:title]")?.attr("content"))
        if (title.isBlank()) throw structureChanged("Work title not found")
        val cover = firstText(site.cover.takeIf(String::isNotBlank)?.let { document.selectFirst(it)?.sourceImage() },
            document.selectFirst("meta[property=og:image]")?.absUrl("content"))
        val synopsis = firstText(site.synopsis.takeIf(String::isNotBlank)?.let { document.selectFirst(it)?.text() },
            document.selectFirst("meta[property=og:description], meta[name=description]")?.attr("content"))
        return Manga(checkNotNull(workKey(url)), id, title, cover, url, author = PageMetadata.author(document), artist = PageMetadata.artist(document),
            description = synopsis, genres = PageMetadata.genres(document), status = PageMetadata.status(document),
            type = PageMetadata.type(document), contentLanguage = site.language)
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val url = workUrl(mangaUrlOrId)
        val key = checkNotNull(workKey(url))
        val chapterPath = site.chapterDocument
        val rendered = if (chapterPath != null && site.browserCatalogue)
            fetchDocumentReusingRecent(url).takeIf { it.selectFirst(site.chapters) != null &&
                it.selectFirst(".pagination a[data-page]") == null } else null
        val documents = if (rendered != null) listOf(rendered) else if (chapterPath == null) listOf(fetchDocumentReusingRecent(url)) else buildList {
            val visited = hashSetOf<String>()
            var totalPages: Int? = null
            for (page in 1..200) {
                val endpoint = chapterPath(url, page)
                if (!visited.add(endpoint)) break
                val text = fetchText(endpoint, mapOf("Referer" to url, "X-Requested-With" to "XMLHttpRequest"),
                    postForm = site.chapterForm?.invoke(page)) { headers ->
                    if (page == 1) totalPages = site.chapterPageCountHeader?.let { headers[it]?.toIntOrNull() }
                }
                val doc = Jsoup.parse(text, endpoint)
                add(doc)
                if (totalPages != null) {
                    if (page >= checkNotNull(totalPages)) break
                } else {
                    val more = site.chapterPageNumber?.let(doc::select).orEmpty().any { link ->
                        link.attr("data-page").toIntOrNull()?.let { it > page } == true
                    }
                    if (!more) break
                }
                if (page == 200) throw structureChanged("Chapter list exceeds the supported page limit")
            }
        }
        val rows = documents.flatMap { it.select(site.chapters) }
        val chapterRowsByParent = rows.groupingBy { it.parent() }.eachCount()
        val now = Instant.now().toEpochMilli()
        return rows.mapNotNull { row ->
            val link = if (row.`is`("a[href]")) row else row.selectFirst("a[href]") ?: return@mapNotNull null
            val chapterUrl = verifiedUrl(link.absUrl("href")) ?: return@mapNotNull null
            if (chapterUrl.toString() == url || chapterUrl.encodedPath.startsWith("/auth/")) return@mapNotNull null
            val title = firstText(row.selectFirst(site.chapterTitle)?.text(), link.attr("aria-label"), link.text())
            if (title.isBlank()) return@mapNotNull null
            val container = row.parent()?.takeIf { row == link && chapterRowsByParent[it] == 1 }
            val timed = row.chapterDeadline() ?: container?.chapterDeadline()
            val scope = container ?: row
            val denied = scope.selectFirst("[data-locked=true], [data-locked=1], [data-access=false], [data-access=0]") != null
            val granted = scope.selectFirst("[data-access=true], [data-access=1], [data-purchased=true], [data-unlocked=true], [data-locked=false], [data-locked=0]") != null
            val locked = denied || (!granted && ((timed != null && timed > now) || row.`is`(site.chapterLock) || container?.`is`(site.chapterLock) == true ||
                row.selectFirst(site.chapterLock) != null))
            // Preserve the repository key of chapters saved before a publisher's domain move.
            val chapterId = site.previousHost?.let { chapterUrl.newBuilder().host(it).build() } ?: chapterUrl
            Chapter(chapterId.toString(), key, id, title, parseChapterNumber(title), chapterUrl.toString(),
                dateUpload = parseIsoInstant(row.selectFirst("time[datetime]:not([data-unlock])")?.attr("datetime")).takeIf { it > 0 }
                    ?: PublishedDate.of(if (locked) row else rowArea(row, rows)),
                isLocked = locked, language = site.language, unlockAtMillis = timed.takeIf { locked })
        }.distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    /** Dates often sit beside the link, in the largest block that still describes this chapter only. */
    private fun rowArea(row: Element, rows: List<Element>): Element {
        var area = row
        for (parent in row.parents().take(3)) {
            if (rows.count { it === parent || parent in it.parents() } != 1) break
            area = parent
        }
        return area
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = verifiedUrl(chapterUrlOrId)?.toString() ?: throw structureChanged("Invalid chapter address")
        val document = fetchDocument(url)
        val readerState = if (site.readerState) themeReaderState(document) else null
        if (readerState?.flag("is_novel") == true || document.selectFirst(".novel-reader-content") != null)
            throw structureChanged("This chapter is a text novel without page images")
        if (document.selectFirst(READER_LOCK) != null)
            throw SourceException(SourceErrorKind.LOCKED, id, "This chapter requires access on $name")
        val selected = document.select(site.pages)
        if (site.browserCatalogue && site.readerDom != null && selected.size in 1..2000 &&
            document.selectFirst("main[data-pyra-catalogue]") != null) {
            return ChapterContent(emptyList(), selected.size, url)
        }
        // A browser-generated image ticket is bound to its originating document.
        // Preserve the actual slots, letting the publisher load them in the reader session.
        if (site.readerDom != null && site.documentBoundImagePath != null && selected.any { it.sourceImage().toHttpUrlOrNull()?.let { image ->
                image.host == base.host && image.encodedPath == site.documentBoundImagePath && image.queryParameter("t") != null
            } == true }) {
            val count = document.select(site.readerDom).size
            if (count in 1..2000) return ChapterContent(emptyList(), count, url)
        }
        val images = selected.map { element ->
            if (site.encodedImages) element.attr("data-img").decodeVisibleBase64().toHttpUrlOrNull()
                ?.takeIf(HttpUrl::isHttps)?.toString().orEmpty()
            else element.sourceImage()
        }
        val manifest = readerState?.takeUnless { it.flag("protected") }?.let { themeReaderImages(it, url) }.orEmpty()
        val preferManifest = manifest.size > images.size || (manifest.size == images.size && images.any(String::isBlank))
        val urls = if (preferManifest) manifest else images
        val headers = imageRequestHeaders(url)
        val pages = urls.mapIndexedNotNull { index, image ->
            image.takeIf(String::isNotBlank)?.let { Page(index, url, it, headers) }
        }
        val missing = urls.size - pages.size
        if (urls.isEmpty() || (missing > 0 && readerState?.flag("protected") == true))
            throw structureChanged("The reader did not return public page rows")
        return ChapterContent(pages, withheldPageCount = missing, webUrl = url)
    }

    override fun imageRequestHeaders(pageUrl: String): Map<String, String> =
        if (site.imageReferer) mapOf("Referer" to (verifiedUrl(pageUrl)?.toString() ?: "$baseUrl/"))
        else super.imageRequestHeaders(pageUrl)

    private fun themeReaderState(document: Document): JsonObject? = document.select("script")
        .firstNotNullOfOrNull { script -> THEME_READER.find(script.data())?.groupValues?.get(1) }
        ?.let { payload -> runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() }

    private fun themeReaderImages(state: JsonObject, chapterUrl: String): List<String> {
        val base = chapterUrl.toHttpUrl()
        val images = state.arr("sources").filterIsInstance<JsonObject>()
            .firstNotNullOfOrNull { source -> source.arr("images").takeIf(List<*>::isNotEmpty) }
            .orEmpty()
        return images.map { image ->
            (image as? JsonPrimitive)?.content?.takeIf(String::isNotBlank)
                ?.let(base::resolve)?.takeIf(HttpUrl::isHttps)?.toString().orEmpty()
        }
    }

    override fun renderedChapterRequest(chapterUrl: String): RenderedChapterRequest? {
        val selector = site.readerDom ?: return null
        return verifiedUrl(chapterUrl)?.let { RenderedChapterRequest(it.toString(), selector) }
    }

    override fun workIdOf(url: String): String? = workKey(url)

    private fun workKey(raw: String): String? {
        val url = verifiedUrl(raw) ?: return null
        val expected = site.workPath.trim('/').split('/').filter(String::isNotEmpty)
        val segments = url.pathSegments.filter(String::isNotEmpty)
        return segments.lastOrNull()?.takeIf { segments.size == expected.size + 1 && segments.dropLast(1) == expected &&
            it !in NON_WORK_PATHS && url.queryParameter("chapter") == null }
    }

    protected fun workUrl(raw: String): String {
        if (raw.toHttpUrlOrNull() != null) {
            if (workKey(raw) == null) throw structureChanged("Invalid work address")
            return requireNotNull(verifiedUrl(raw)).toString()
        }
        val builder = base.newBuilder()
        site.workPath.trim('/').takeIf(String::isNotEmpty)?.let(builder::addPathSegments)
        builder.addPathSegment(raw)
        return builder.build().toString()
    }

    private fun verifiedUrl(raw: String): HttpUrl? {
        val url = raw.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return when (url.host.removePrefix("www.")) {
            base.host.removePrefix("www.") -> url
            site.previousHost -> url.newBuilder().host(base.host).build()
            else -> null
        }
    }

    private fun knownEmptySearch(document: Document): Boolean =
        (id == "violetmanga" && document.selectFirst(".listupd")?.text()?.trim().equals("Not Found", true)) ||
            document.selectFirst(".no-results, .not-found, .empty-state, .lib-empty, .browse-empty, .rdx-search-empty") != null ||
            document.selectFirst(site.cards) != null

    companion object {
        private val VIOLET_SEPARATORS = Regex("""[\s\p{Pd}'’‘]+""")
        private val THEME_READER = Regex("""(?s)ts_reader\.run\(\s*(\{.*?\})\s*\)\s*;?""")
        private const val NOVEL_LABELS = "[data-type=novel], .novel-badge, .novelabel"
        private const val READER_LOCK = ".lock-card .lock-status, .locked-chapter, .chapter-locked, .r-paywall, .reader-paywall"
        private val NON_WORK_PATHS = setOf("page", "list-mode", "list", "search", "latest", "popular", "browse", "manga", "comics", "series")
    }
}

private fun String.decodeVisibleBase64(): String =
    runCatching { Base64.getDecoder().decode(this).toString(Charsets.UTF_8) }.getOrDefault("")

fun firstText(vararg values: String?): String = values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

fun Element.sourceImage(): String = IMAGE_ATTRIBUTES.asSequence()
    .filter { attr(it).isNotBlank() }
    .map(::absUrl)
    .firstOrNull { candidate ->
        candidate.toHttpUrlOrNull()?.isHttps == true &&
            !PLACEHOLDER.matches(candidate.substringBefore('?').substringAfterLast('/'))
    }.orEmpty()

private val BACKGROUND = Regex("""background(?:-image)?\s*:\s*url\(\s*['"]?(https://[^'")]+)""")

/** Some catalogues paint the cover behind an empty block instead of using an image. */
fun Element.backgroundImage(): String = select("[style*=url]").firstNotNullOfOrNull { BACKGROUND.find(it.attr("style"))?.groupValues?.get(1) }.orEmpty()

private val IMAGE_ATTRIBUTES = listOf("data-src", "data-original", "data-lazy-src", "data-img", "data-url",
    "data-page-image-url", "src")
private val PLACEHOLDER = Regex("(?i)(?:placeholder|loading|blank|spacer|transparent)[-_a-z0-9]*\\.(?:png|gif|svg|webp)")

package com.pyramanga.app.data.remote.sources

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

internal class HtmlCatalogue(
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
    val chapterDocument: ((String, Int) -> String)? = null,
    val chapterPageNumber: String? = null,
    val chapterPageCountHeader: String? = null,
    val chapterForm: ((Int) -> Map<String, String>)? = null,
    val chapterLock: String = ".locked, .premium, [data-locked=true]",
    val hasLockedChapters: Boolean = false,
    val imageReferer: Boolean = false,
    val readerState: Boolean = false,
    val encodedTitle: Boolean = false,
    val encodedImages: Boolean = false
)

/** Shared parser for server-rendered catalogues. Each entry defines its own known page structure. */
internal open class HtmlCatalogueSource(
    client: OkHttpClient,
    private val site: HtmlCatalogue
) : HttpMangaSource(client), RenderedChapterSource {
    override val id = site.id
    override val name = site.name
    override val baseUrl = site.url
    override val lang = listOf(site.language)
    override val type = SourceType.HTML
    override val capabilities = SourceCapabilities(site.sorts, site.search != null, false, PageAccess.FULL,
        hasLockedChapters = site.hasLockedChapters)
    private val base = baseUrl.toHttpUrl()

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(page > 0 && sortOrder in capabilities.sortOrders && genreId == null)
        return parseCatalogue(fetchDocument(site.browse(page, sortOrder)), page, searching = false)
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        require(page > 0)
        // Violet displays typographic apostrophes, but its title index matches ASCII punctuation.
        val searchTerm = if (id == "violetmanga") query.replace('’', '\'').replace('‘', '\'') else query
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
                element.selectFirst("h2, h3, .title")?.text(), link.text())
            if (title.isBlank() || element.selectFirst("[data-type=novel], .novel-badge") != null) return@mapNotNull null
            Manga(key, id, title, image?.sourceImage().orEmpty(), url, contentLanguage = site.language)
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
        return Manga(checkNotNull(workKey(url)), id, title, cover, url, description = synopsis, contentLanguage = site.language)
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val url = workUrl(mangaUrlOrId)
        val key = checkNotNull(workKey(url))
        val chapterPath = site.chapterDocument
        val documents = if (chapterPath == null) listOf(fetchDocumentReusingRecent(url)) else buildList {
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
        return documents.flatMap { it.select(site.chapters) }.mapNotNull { row ->
            val link = if (row.`is`("a[href]")) row else row.selectFirst("a[href]") ?: return@mapNotNull null
            val chapterUrl = verifiedUrl(link.absUrl("href")) ?: return@mapNotNull null
            if (chapterUrl.toString() == url || chapterUrl.encodedPath.startsWith("/auth/")) return@mapNotNull null
            val title = firstText(row.selectFirst(site.chapterTitle)?.text(), link.attr("aria-label"), link.text())
            if (title.isBlank()) return@mapNotNull null
            val container = row.parent()
            val timed = unlockTime(row) ?: container?.let(::unlockTime)
            val locked = timed != null || row.`is`(site.chapterLock) || container?.`is`(site.chapterLock) == true ||
                row.selectFirst(site.chapterLock) != null
            Chapter(chapterUrl.toString(), key, id, title, parseChapterNumber(title), chapterUrl.toString(),
                dateUpload = parseIsoInstant(row.selectFirst("time[datetime]")?.attr("datetime")),
                isLocked = locked, language = site.language, unlockAtMillis = timed)
        }.distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = verifiedUrl(chapterUrlOrId)?.toString() ?: throw structureChanged("Invalid chapter address")
        val document = fetchDocument(url)
        if (document.selectFirst(".lock-card .lock-status") != null)
            throw SourceException(SourceErrorKind.LOCKED, id, "This chapter requires access on $name")
        val selected = document.select(verifiedReaderLayouts[id] ?: site.pages)
        val images = selected.map { element ->
            if (site.encodedImages) element.attr("data-img").decodeVisibleBase64().toHttpUrlOrNull()
                ?.takeIf(HttpUrl::isHttps)?.toString().orEmpty()
            else element.sourceImage()
        }
        val urls = if (images.isEmpty() && site.readerState) parseThemeReader(document) else images
        if (urls.isEmpty() || urls.any(String::isBlank)) {
            if (document.selectFirst(".locked-chapter, .chapter-locked, .r-paywall, .reader-paywall") != null)
                throw SourceException(SourceErrorKind.LOCKED, id, "This chapter requires access on $name")
            throw structureChanged("The reader did not return complete page images")
        }
        return ChapterContent(urls.mapIndexed { index, image -> Page(index, url, image, imageRequestHeaders(url)) }, webUrl = url)
    }

    override fun imageRequestHeaders(pageUrl: String): Map<String, String> =
        if (site.imageReferer) mapOf("Referer" to (verifiedUrl(pageUrl)?.toString() ?: "$baseUrl/"))
        else super.imageRequestHeaders(pageUrl)

    private fun parseThemeReader(document: Document): List<String> = document.select("script")
        .firstNotNullOfOrNull { script -> THEME_READER.find(script.data())?.groupValues?.get(1) }
        ?.let { payload -> runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() }
        ?.arr("sources")?.filterIsInstance<JsonObject>()
        ?.firstNotNullOfOrNull { source -> source.arr("images").takeIf(List<*>::isNotEmpty) }
        ?.map { image -> (image as? JsonPrimitive)?.content?.toHttpUrlOrNull()
            ?.takeIf(HttpUrl::isHttps)?.toString().orEmpty() }.orEmpty()

    override fun renderedChapterRequest(chapterUrl: String): RenderedChapterRequest? {
        val selector = site.readerDom ?: return null
        return verifiedUrl(chapterUrl)?.let { RenderedChapterRequest(it.toString(), selector) }
    }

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
            return raw
        }
        val builder = base.newBuilder()
        site.workPath.trim('/').takeIf(String::isNotEmpty)?.let(builder::addPathSegments)
        builder.addPathSegment(raw)
        return builder.build().toString()
    }

    private fun verifiedUrl(raw: String): HttpUrl? = raw.toHttpUrlOrNull()?.takeIf { url ->
        url.isHttps && url.host.removePrefix("www.") == base.host.removePrefix("www.") &&
            url.port == 443 && url.username.isEmpty() && url.password.isEmpty()
    }

    private fun knownEmptySearch(document: Document): Boolean =
        document.selectFirst(".no-results, .not-found, .empty-state, .lib-empty, .browse-empty, .rdx-search-empty") != null ||
            document.selectFirst(site.cards) != null

    private fun unlockTime(element: Element): Long? {
        val data = element.selectFirst(UNLOCK_SELECTOR) ?: element
        return UNLOCK_ATTRIBUTES.firstNotNullOfOrNull { attr ->
            val raw = data.attr(attr)
            val date = raw.toLongOrNull()?.let { if (it < 100_000_000_000L) it * 1000 else it } ?: parseIsoInstant(raw)
            date.takeIf { it > Instant.now().toEpochMilli() }
        }
    }

    companion object {
        private val THEME_READER = Regex("""(?s)ts_reader\.run\(\s*(\{.*?\})\s*\)\s*;?""")
        private val NON_WORK_PATHS = setOf("page", "list-mode", "list", "search", "latest", "popular", "browse", "manga", "comics", "series")
        private val UNLOCK_ATTRIBUTES = listOf("data-unlock-at", "data-unlock-time", "data-free-at", "data-available-at")
        private val UNLOCK_SELECTOR = UNLOCK_ATTRIBUTES.joinToString(", ") { "[$it]" }
    }
}

private fun String.decodeVisibleBase64(): String =
    runCatching { Base64.getDecoder().decode(this).toString(Charsets.UTF_8) }.getOrDefault("")

internal fun firstText(vararg values: String?): String = values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

internal fun Element.sourceImage(): String = IMAGE_ATTRIBUTES.asSequence()
    .map(::absUrl)
    .firstOrNull { candidate ->
        candidate.toHttpUrlOrNull()?.isHttps == true &&
            !PLACEHOLDER.matches(candidate.substringBefore('?').substringAfterLast('/'))
    }.orEmpty()

private val IMAGE_ATTRIBUTES = listOf("data-src", "data-original", "data-lazy-src", "data-img", "data-url",
    "data-page-image-url", "src")
private val PLACEHOLDER = Regex("(?i)(?:placeholder|loading|blank|spacer|transparent)[-_a-z0-9]*\\.(?:png|gif|svg|webp)")

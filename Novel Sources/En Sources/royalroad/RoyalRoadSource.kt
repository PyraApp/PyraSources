package com.pyramanga.sources.royalroad

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

/** Royal Road, where authors publish web fiction chapter by chapter. */
class RoyalRoadSource(client: OkHttpClient) : HttpMangaSource(client), NovelSource {
    override val id = "royalroad"
    override val name = "Royal Road"
    override val baseUrl = "https://www.royalroad.com"
    override val type = SourceType.HTML
    override val lang = listOf("en")
    override val capabilities = SourceCapabilities(listOf(MangaSortOrder.POPULAR, MangaSortOrder.LATEST, MangaSortOrder.NEWEST),
        supportsSearch = true, supportsGenreFilter = false, pageAccess = PageAccess.FULL)

    private fun path(value: String) = Regex("/fiction/(\\d+)(?:/([^/?#]+))?").find(value)
    override fun workIdOf(url: String) = path(url)?.groupValues?.get(1)

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> = list(fetchDocument("/fictions/" + when (sortOrder) {
        MangaSortOrder.LATEST -> "latest-updates"; MangaSortOrder.NEWEST -> "new"; else -> "active-popular" } + "?page=$page"), page)
    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> =
        if (query.isBlank()) Paginated(emptyList(), page, false) else list(fetchDocument("/fictions/search?page=$page&title=${encodeQueryParam(query)}"), page)

    private fun list(document: Document, page: Int): Paginated<Manga> {
        val works = document.select(".fiction-list-item").mapNotNull { row ->
            // The cover links to the work too, and it comes first.
            val link = row.selectFirst(".fiction-title a[href]") ?: row.select("a[href*='/fiction/']").firstOrNull { it.hasText() } ?: return@mapNotNull null
            val key = workIdOf(link.absUrl("href")) ?: return@mapNotNull null
            Manga(key, id, link.text().trim(), row.selectFirst("img")?.sourceImage().orEmpty(), link.absUrl("href"), genres = row.select(".tags a").eachText(),
                status = PageMetadata.statusOf(row.select(".label").eachText().joinToString(" ")), type = "novel", contentLanguage = "en")
        }.distinctBy(Manga::id)
        if (works.isEmpty() && document.selectFirst(".fiction-list, .search-container") == null) throw structureChanged("The fiction list is missing")
        return Paginated(works, page, document.selectFirst(".pagination a[data-page='${page + 1}'], .pagination li.page-active + li a") != null)
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val url = if (mangaUrlOrId.startsWith("http")) mangaUrlOrId else "$baseUrl/fiction/$mangaUrlOrId"
        val document = fetchDocumentReusingRecent(url)
        val title = document.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { throw structureChanged("The fiction has no title") }
        return Manga(workIdOf(url) ?: throw structureChanged("Invalid fiction address"), id, title, document.selectFirst(".cover-art-container img, .fic-header img")?.sourceImage().orEmpty(), url,
            author = document.selectFirst("h4 a[href*='/profile/']")?.text().orEmpty(), description = document.selectFirst(".description .hidden-content, .description")?.wholeText()?.trim().orEmpty(),
            genres = document.select(".tags a").eachText(), status = PageMetadata.statusOf(document.select(".fiction-info .label").eachText().joinToString(" ")),
            rating = document.selectFirst("meta[property='books:rating:value']")?.attr("content")?.toFloatOrNull()?.times(2)?.takeIf { it > 0 }, type = "novel", contentLanguage = "en")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val url = if (mangaUrlOrId.startsWith("http")) mangaUrlOrId else "$baseUrl/fiction/$mangaUrlOrId"
        val work = workIdOf(url) ?: throw structureChanged("Invalid fiction address")
        val rows = fetchDocumentReusingRecent(url).select("#chapters tbody tr").ifEmpty { throw structureChanged("The chapter table is missing") }
        return rows.mapIndexedNotNull { index, row ->
            val link = row.selectFirst("a[href*='/chapter/']") ?: return@mapIndexedNotNull null
            val address = link.absUrl("href")
            val key = address.substringAfter("/chapter/").substringBefore('/')
            Chapter(key, work, id, link.text().trim(), (index + 1).toFloat(), address, dateUpload = parseIsoInstant(row.selectFirst("time[datetime]")?.attr("datetime")), language = "en")
        }.asReversed().mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getText(chapterUrlOrId: String): NovelText {
        val document = fetchDocument(chapterUrlOrId)
        val body = document.selectFirst(".chapter-inner.chapter-content, .chapter-content") ?: throw structureChanged("The chapter text is missing")
        // The site marks paragraphs which only copies of the page should show.
        val hidden = document.select("style").flatMap { Regex("\\.(\\w+)\\s*\\{[^}]*display:\\s*none").findAll(it.data()).map { match -> match.groupValues[1] }.toList() }
        hidden.forEach { body.getElementsByClass(it).remove() }
        return NovelText(NovelMarkup.blocks(body), chapterUrlOrId, document.selectFirst("h1")?.text().orEmpty())
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(RoyalRoadSource(client))
}

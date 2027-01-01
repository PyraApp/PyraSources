package com.pyramanga.sources.asmotoon

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.ChapterContent
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.model.Paginated
import com.pyramanga.app.domain.model.SourceType
import com.pyramanga.app.domain.source.PageAccess
import com.pyramanga.app.domain.source.SourceCapabilities
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class AsmoToonSource(client: OkHttpClient) : HttpMangaSource(client) {
    override val id = "asmotoon"
    override val name = "AsmoToon"
    override val baseUrl = "https://asmotoon.com"
    override val lang = listOf("en")
    override val type = SourceType.BOTH
    override val capabilities = SourceCapabilities(
        listOf(MangaSortOrder.LATEST), true, false, PageAccess.FULL, hasLockedChapters = true
    )

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(page > 0 && sortOrder in capabilities.sortOrders && genreId == null)
        val document = fetchDocument("/recently-updated?page=$page")
        val works = document.select("article.ru-card").mapNotNull { card ->
            val cover = card.selectFirst("a.ru-cover[href]") ?: return@mapNotNull null
            val titleLink = card.select("a[href]").firstOrNull {
                it.attr("href") == cover.attr("href") && it.text().isNotBlank()
            }
            workCard(cover, titleLink?.text())
        }.distinctBy(Manga::id)
        if (works.isEmpty()) throw structureChanged("AsmoToon updates are missing")
        return Paginated(works, page, document.selectFirst("a.ru-page[aria-label='Next page']") != null)
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        require(page > 0)
        if (page > 1 || query.isBlank()) return Paginated(emptyList(), page, false)
        val document = fetchDocument("/?browse=1&q=${encodeQueryParam(query)}")
        val grid = document.selectFirst("#series-grid")
        if (grid == null && document.select("p").none { it.text().startsWith("No series found", ignoreCase = true) }) {
            throw structureChanged("AsmoToon search results are missing")
        }
        val works = grid?.select("a[href]:not([data-type=novel])").orEmpty().mapNotNull { card ->
            workCard(card, card.selectFirst("h2")?.text())
        }.distinctBy(Manga::id)
        return Paginated(works, page, false)
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val url = workUrl(mangaUrlOrId)
        val document = fetchDocumentReusingRecent(url.toString())
        val title = document.selectFirst("h1.l2-title")?.text().orEmpty()
        if (title.isBlank()) throw structureChanged("AsmoToon work title is missing")
        return Manga(
            url.pathSegments.single(), id, title, document.selectFirst("meta[property='og:image']")?.absUrl("content").orEmpty(),
            url.toString(), description = document.selectFirst("#series-desc")?.text().orEmpty(), contentLanguage = "en"
        )
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val url = workUrl(mangaUrlOrId)
        val slug = url.pathSegments.single()
        val details = fetchDocumentReusingRecent(url.toString()).selectFirst("#chapters-list[data-series-uid][data-series-slug]")
            ?: throw structureChanged("AsmoToon chapter list is missing")
        val seriesId = details.attr("data-series-uid")
        if (seriesId.isBlank() || details.attr("data-series-slug") != slug) {
            throw structureChanged("AsmoToon chapter list has an invalid work identity")
        }
        // The site requests the whole list when loading its offline chapter list.
        val endpoint = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("_chapters_html", "1")
            .addQueryParameter("series_uid", seriesId)
            .addQueryParameter("series_slug", slug)
            .build()
        val body = fetchText(endpoint.toString(), mapOf("Accept" to "application/json", "Referer" to url.toString()))
        val data = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw structureChanged("AsmoToon did not return its chapter list")
        val count = data.int("chapter_count")?.takeIf { it >= 0 }
            ?: throw structureChanged("AsmoToon chapter count is missing")
        val rows = Jsoup.parseBodyFragment(data.str("rows_html"), baseUrl).select("a.chapter-row[data-ch-uid][href]")
        if (!data.flag("success") || rows.size != count) throw structureChanged("AsmoToon chapter list is incomplete")
        val chapters = rows.mapNotNull { row ->
            val chapterUrl = sourceUrl(row.absUrl("href"), chapter = true) ?: return@mapNotNull null
            val label = row.attr("data-ch-label").ifBlank { row.text() }
            val key = row.attr("data-ch-uid")
            if (label.isBlank() || key.isBlank() || row.attr("data-series-slug") != slug) return@mapNotNull null
            val locked = row.attr("data-ch-locked") in setOf("1", "true")
            Chapter(
                key, slug, id, label, parseChapterNumber(label), chapterUrl.toString(),
                dateUpload = epochMillis(row.attr("data-ch-date")) ?: 0L,
                isLocked = locked, language = "en",
                unlockAtMillis = row.chapterDeadline().takeIf { locked }
            )
        }.distinctBy(Chapter::id)
        if (chapters.size != count) throw structureChanged("AsmoToon chapter identities are incomplete")
        return chapters.mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = sourceUrl(chapterUrlOrId, chapter = true)?.toString()
            ?: throw structureChanged("AsmoToon chapter address is invalid")
        val images = fetchDocument(url).select("img.reader-page[data-page]")
        if (images.isEmpty()) throw structureChanged("AsmoToon reader pages are missing")
        val positions = images.map { it.attr("data-page").toIntOrNull() ?: 0 }
        if (positions.any { it !in 1..2000 } || positions.distinct().size != images.size)
            throw structureChanged("AsmoToon reader positions are ambiguous")
        val pages = images.mapIndexedNotNull { index, image ->
            image.sourceImage().takeIf(String::isNotBlank)?.let {
                Page(positions[index] - 1, url, it, imageRequestHeaders(url))
            }
        }.sortedBy { it.index }
        return ChapterContent(pages, positions.max() - pages.size, url)
    }

    override fun imageRequestHeaders(pageUrl: String): Map<String, String> =
        mapOf("Referer" to (sourceUrl(pageUrl, chapter = true)?.toString() ?: "$baseUrl/"))

    private fun workCard(link: Element, label: String?): Manga? {
        val url = sourceUrl(link.absUrl("href"), chapter = false) ?: return null
        val cover = link.selectFirst("img")
        val title = firstText(label, cover?.attr("alt"))
        if (title.isBlank()) return null
        return Manga(url.pathSegments.single(), id, title, cover?.sourceImage().orEmpty(), url.toString(), contentLanguage = "en")
    }

    private fun workUrl(value: String): HttpUrl {
        val url = if (value.toHttpUrlOrNull() == null) baseUrl.toHttpUrl().newBuilder().addPathSegment(value).build().toString() else value
        return sourceUrl(url, chapter = false) ?: throw structureChanged("AsmoToon work address is invalid")
    }

    private fun sourceUrl(raw: String, chapter: Boolean): HttpUrl? = raw.toHttpUrlOrNull()?.takeIf { url ->
        val slug = url.pathSegments.singleOrNull() ?: return@takeIf false
        url.isHttps && url.host == "asmotoon.com" && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
            slug.isNotBlank() && !slug.startsWith("novel-") && ("-chapter-" in slug) == chapter
    }

    private fun epochMillis(value: String): Long? = value.toLongOrNull()?.takeIf { it in 1L..9_999_999_999L }?.times(1_000L)
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(AsmoToonSource(client))
}

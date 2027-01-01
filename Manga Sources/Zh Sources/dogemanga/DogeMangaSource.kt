package com.pyramanga.sources.dogemanga

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.ChapterContent
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.model.Paginated
import com.pyramanga.app.domain.model.SourceType
import com.pyramanga.app.domain.source.PageAccess
import com.pyramanga.app.domain.source.SourceCapabilities
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.Locale

class DogeMangaSource(client: OkHttpClient) : HttpMangaSource(client) {
    override val id = "dogemanga"
    override val name = "Doge Manga"
    override val baseUrl = "https://dogemanga.com"
    override val lang = listOf("zh")
    override val type = SourceType.BOTH
    override val capabilities = SourceCapabilities(listOf(POPULAR, LATEST), true, false, PageAccess.FULL)
    private val base = baseUrl.toHttpUrl()

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(page > 0 && sortOrder in capabilities.sortOrders && genreId == null)
        val endpoint = if (sortOrder == LATEST) "/_search?s=1" else "/_search"
        var data = listResponse(endpoint)
        for (current in 2..page) {
            val next = data.str("next").takeIf(String::isNotBlank)?.let(base::resolve)?.takeIf {
                it.isHttps && it.host == base.host && it.encodedPath == "/_search"
            } ?: return Paginated(emptyList(), page, false)
            data = listResponse(next.toString())
        }
        return catalogue(data, page)
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        require(page > 0)
        return catalogue(listResponse("/_search?q=${encodeQueryParam(query)}&o=${(page.toLong() - 1) * 24}"), page)
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val key = key(mangaUrlOrId, "m")
        val url = "$baseUrl/m/$key"
        val doc = fetchDocumentReusingRecent(url)
        val title = doc.selectFirst(".site-main-content .site-card__manga-title")?.text().orEmpty()
        if (title.isBlank()) throw structureChanged("Doge Manga work title is missing")
        return Manga(key, id, title, doc.selectFirst("img.site-manga__cover-image")?.sourceImage().orEmpty(), url,
            author = doc.select(".site-main-content .site-card h4 a").joinToString { it.text() },
            description = doc.selectFirst(".site-card__brief")?.text().orEmpty(), contentLanguage = "zh")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val work = key(mangaUrlOrId, "m")
        val doc = fetchDocumentReusingRecent("$baseUrl/m/$work")
        return doc.select("#site-manga__tab-pane-all a.site-manga-thumbnail__link").mapNotNull { anchor ->
            val raw = anchor.absUrl("href").toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.takeIf { it.matches(ID) }
                ?: return@mapNotNull null
            val title = firstText(anchor.selectFirst("span.text-center")?.text(), anchor.attr("title"))
            if (title.isBlank()) return@mapNotNull null
            Chapter(raw, work, id, title, parseChapterNumber(title), "$baseUrl/p/$raw", language = "zh")
        }.distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = "$baseUrl/p/${key(chapterUrlOrId, "p")}"
        val doc = fetchDocument(url)
        val urls = doc.select("img.site-reader__image").map { it.sourceImage() }
        if (urls.isEmpty()) throw structureChanged("Doge Manga chapter pages are missing")
        val pages = urls.mapIndexedNotNull { index, image ->
            image.takeIf(String::isNotBlank)?.let { Page(index, url, it, imageRequestHeaders(url)) }
        }
        return ChapterContent(pages, urls.size - pages.size, url)
    }

    private fun catalogue(data: JsonObject, page: Int): Paginated<Manga> {
        val html = data.arr("manga_cards").mapNotNull { (it as? JsonPrimitive)?.content }.joinToString("")
        val doc = Jsoup.parseBodyFragment(html, baseUrl)
        val works = doc.select(".site-card[data-manga-id]").mapNotNull { card ->
            val key = card.attr("data-manga-id").takeIf { it.matches(ID) } ?: return@mapNotNull null
            val title = card.selectFirst(".site-card__manga-title")?.text()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            Manga(key, id, title, card.selectFirst("img.card-img-top")?.sourceImage().orEmpty(),
                "$baseUrl/m/$key", contentLanguage = "zh")
        }.distinctBy(Manga::id)
        return Paginated(works, page, data.str("next").isNotBlank())
    }

    private suspend fun listResponse(path: String): JsonObject {
        val body = fetchText(path, mapOf("Accept" to "application/json", "X-Requested-With" to "XMLHttpRequest"))
        val json = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        return json?.takeIf { "manga_cards" in it } ?: throw structureChanged("Doge Manga catalogue is missing")
    }

    private fun key(raw: String, path: String): String {
        val url = raw.toHttpUrlOrNull()
        val key = if (url == null) raw else if (url.isHttps && url.host == base.host &&
            url.pathSegments.firstOrNull() == path) url.pathSegments.getOrNull(1).orEmpty() else ""
        return key.takeIf { it.matches(ID) } ?: throw structureChanged("Invalid Doge Manga identity")
    }

    companion object {
        private val ID = Regex("[A-Za-z0-9_-]{1,50}")
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(DogeMangaSource(client))
}

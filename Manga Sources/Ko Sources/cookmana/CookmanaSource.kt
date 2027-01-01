package com.pyramanga.sources.cookmana

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.ChapterContent
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.model.MangaStatus
import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.model.Paginated
import com.pyramanga.app.domain.model.SourceType
import com.pyramanga.app.domain.source.PageAccess
import com.pyramanga.app.domain.source.SourceCapabilities
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.text.Normalizer

class CookmanaSource(client: OkHttpClient) : HttpMangaSource(client) {
    override val id = "cookmana"
    override val name = "Cookmana"
    override val baseUrl = "https://cookmana12.com"
    override val lang = listOf("ko")
    override val type = SourceType.BOTH
    override val capabilities = SourceCapabilities(listOf(LATEST, POPULAR), true, false, PageAccess.FULL)

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(page > 0 && sortOrder in capabilities.sortOrders && genreId == null)
        val order = if (sortOrder == POPULAR) "popular" else "lastest"
        val body = json("/api/$order/list?page=$page&type=0&pageSize=30")
        return Paginated(body.arr("data").filterIsInstance<JsonObject>().mapNotNull(::manga), page,
            page < (body.int("last_page") ?: page))
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        val body = json("/api/search?key=${encodeQueryParam(query)}&page=$page&pageSize=30").obj("data")
            ?: throw structureChanged("Cookmana search data is missing")
        return Paginated(body.arr("list").filterIsInstance<JsonObject>().mapNotNull(::manga), page,
            page.toLong() * 30 < (body.int("total") ?: 0))
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val key = key(mangaUrlOrId, "episode")
        val url = "$baseUrl/episode/$key"
        val doc = fetchDocumentReusingRecent(url)
        val title = doc.selectFirst(".dt-left-tt h1")?.text().orEmpty()
        if (title.isBlank()) throw structureChanged("Cookmana catalogue title is missing")
        val cover = Regex("""url\(['"]?([^)'"]+)""").find(doc.selectFirst(".dt-mn-bgimg")?.attr("style").orEmpty())
            ?.groupValues?.get(1).orEmpty().let(::resolveUrl)
        return Manga(key, id, title, cover, url, description = doc.selectFirst(".detail-title2 p")?.text().orEmpty(),
            contentLanguage = "ko")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val work = getMangaDetails(mangaUrlOrId)
        val title = Normalizer.normalize(work.title, Normalizer.Form.NFC)
        val all = mutableListOf<Chapter>()
        for (page in 1..100) {
            val body = json("/api/episode/list/${work.id}?page=$page&order=desc&pageSize=100")
            all += body.arr("data").filterIsInstance<JsonObject>().mapNotNull { chapter ->
                val key = chapter.str("id").takeIf { it.matches(NUMERIC) } ?: return@mapNotNull null
                val rawTitle = Normalizer.normalize(chapter.str("title"), Normalizer.Form.NFC)
                val label = rawTitle.removePrefix(title).trim().ifBlank { rawTitle }
                if (label.isBlank()) return@mapNotNull null
                Chapter(key, work.id, id, label, parseChapterNumber(label), "$baseUrl/detail/$key", language = "ko")
            }
            if (page >= (body.int("last_page") ?: page)) break
        }
        return all.distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val key = key(chapterUrlOrId, "detail")
        val url = "$baseUrl/detail/$key"
        val data = json("/api/detail/$key").obj("data") ?: throw structureChanged("Cookmana chapter data is missing")
        val folder = data.str("folder3").trim('/').takeIf(String::isNotBlank) ?: throw structureChanged("Cookmana image folder is missing")
        val urls = data.str("urls").trim().trimEnd(',').split(',').map(String::trim)
        if (urls.none(String::isNotBlank)) throw structureChanged("Cookmana page list is empty")
        val pages = urls.mapIndexedNotNull { index, raw ->
            if (raw.isBlank()) return@mapIndexedNotNull null
            val file = raw.substringAfterLast('/').substringBefore('?')
            val image = "https://www.pl3040.com/kr/$folder/$file"
            Page(index, url, image, mapOf("Referer" to url))
        }
        return ChapterContent(pages, urls.size - pages.size, url)
    }

    private fun manga(row: JsonObject): Manga? {
        val key = row.str("id").takeIf { it.matches(NUMERIC) } ?: return null
        val title = row.str("title").takeIf(String::isNotBlank) ?: return null
        val cover = row.str("src").takeIf(String::isNotBlank)?.let(::resolveUrl) ?: "https://smallimage.11toon8.com/data/toon_category/$key.webp"
        return Manga(key, id, title, cover, "$baseUrl/episode/$key", author = row.str("author"), description = row.str("content"),
            genres = row.str("tags").split(',').map(String::trim).filter(String::isNotBlank), isAdult = row.flag("isAdult"), contentLanguage = "ko")
    }

    private fun key(raw: String, path: String): String {
        val url = raw.toHttpUrlOrNull()
        val value = if (url == null) raw else if (url.isHttps && url.host == "cookmana12.com" &&
            url.pathSegments.firstOrNull() == path) url.pathSegments.getOrNull(1).orEmpty() else ""
        return value.takeIf { it.matches(NUMERIC) } ?: throw structureChanged("Invalid Cookmana identity")
    }

    private suspend fun json(path: String): JsonObject {
        val body = fetchText(path, mapOf("Accept" to "application/json", "X-Requested-With" to "XMLHttpRequest"))
        return runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw structureChanged("Cookmana returned invalid JSON")
    }

    companion object {
        private val NUMERIC = Regex("[0-9]{1,15}")
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(CookmanaSource(client))
}

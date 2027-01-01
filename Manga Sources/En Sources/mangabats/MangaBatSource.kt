package com.pyramanga.sources.mangabats

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.MangaSortOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

class MangaBatSource(client: OkHttpClient) : HtmlCatalogueSource(client, SITE) {
    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val work = workUrl(mangaUrlOrId)
        val key = work.toHttpUrl().pathSegments.filter(String::isNotBlank).last()
        val endpoint = "/api/manga/${encodeQueryParam(key)}/chapters"
        val headers = mapOf("Accept" to "application/json", "X-Requested-With" to "XMLHttpRequest", "Referer" to work)
        val chapters = linkedMapOf<String, Chapter>()
        var offset = 0
        repeat(200) {
            val root = fetchText("$endpoint?limit=200&offset=$offset", headers)
            val data = runCatching { Json.parseToJsonElement(root) as? JsonObject }.getOrNull()?.obj("data")
            val rows = data?.get("chapters") as? JsonArray ?: throw structureChanged("MangaBat chapter list is missing")
            val pagination = data.obj("pagination")
            if (pagination != null && pagination.int("offset") != offset)
                throw structureChanged("Unexpected MangaBat chapter offset")
            val previousSize = chapters.size
            for (item in rows.filterIsInstance<JsonObject>()) {
                val slug = item.str("chapter_slug").takeIf { it.matches(SLUG) } ?: continue
                val title = item.str("chapter_name").takeIf(String::isNotBlank) ?: continue
                if (slug in chapters) continue
                val number = item.str("chapter_num").toFloatOrNull()?.takeIf(Float::isFinite) ?: -1f
                chapters[slug] = Chapter(slug, key, id, title, number, "$baseUrl/manga/$key/$slug",
                    dateUpload = parseIsoInstant(item.str("updated_at")), language = "en", sourceOrder = chapters.size)
            }
            offset += rows.size
            if (pagination?.flag("has_more") != true) {
                if ((pagination?.int("total") ?: 0) > chapters.size || (offset > 0 && chapters.isEmpty()))
                    throw structureChanged("Incomplete MangaBat chapter list")
                return chapters.values.toList()
            }
            if (chapters.size == previousSize) throw structureChanged("MangaBat chapter list stopped advancing")
        }
        throw structureChanged("MangaBat chapter list exceeds the supported page limit")
    }

    companion object {
        private val SLUG = Regex("[A-Za-z0-9_.-]{1,180}")
        private val SITE = HtmlCatalogue(
            id = "mangabats", name = "MangaBat", url = "https://www.mangabats.com", language = "en", workPath = "manga",
            browse = { page, _ -> "/manga-list/latest-manga?page=$page" }, search = null,
            cards = "a.list-story-item.cover, .list-comic-item-wrap", chapters = "#chapter-list-container a[href]",
            pages = ".container-chapter-reader > img",
            next = ".group_page .page_select + a[href]:not(.page_last), a.page-next, .pagination a[rel=next]",
            // The image CDN expects the publisher origin, as sent by browsers across origins.
            sorts = listOf(MangaSortOrder.LATEST), cover = ".story-info-left img, .manga-info-pic img"
        )
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(MangaBatSource(client))
}

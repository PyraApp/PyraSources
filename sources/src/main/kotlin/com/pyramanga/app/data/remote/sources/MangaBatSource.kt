package com.pyramanga.app.data.remote.sources

import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.MangaSortOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

internal class MangaBatSource(client: OkHttpClient) : HtmlCatalogueSource(client, SITE) {
    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val work = workUrl(mangaUrlOrId)
        val key = work.toHttpUrl().pathSegments.filter(String::isNotBlank).last()
        val root = fetchText("/api/manga/${encodeQueryParam(key)}/chapters",
            mapOf("Accept" to "application/json", "X-Requested-With" to "XMLHttpRequest", "Referer" to work))
        val data = runCatching { Json.parseToJsonElement(root) as? JsonObject }.getOrNull()?.obj("data")
        if (data == null || "chapters" !in data) throw structureChanged("MangaBat chapter list is missing")
        return data.arr("chapters").filterIsInstance<JsonObject>().mapNotNull { item ->
            val slug = item.str("chapter_slug").takeIf { it.matches(SLUG) } ?: return@mapNotNull null
            val title = item.str("chapter_name").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val number = item.str("chapter_num").toFloatOrNull()?.takeIf(Float::isFinite) ?: -1f
            val url = "$baseUrl/manga/$key/$slug"
            Chapter(slug, key, id, title, number, url, dateUpload = parseIsoInstant(item.str("updated_at")), language = "en")
        }.distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    companion object {
        private val SLUG = Regex("[A-Za-z0-9_.-]{1,180}")
        private val SITE = HtmlCatalogue(
            id = "mangabats", name = "MangaBat", url = "https://www.mangabats.com", language = "en", workPath = "manga",
            browse = { page, _ -> "/manga-list/latest-manga?page=$page" }, search = null,
            cards = "a.list-story-item.cover, .list-comic-item-wrap", chapters = "#chapter-list-container a[href]",
            pages = ".container-chapter-reader > img", next = "a.page-next, .pagination a[rel=next]",
            sorts = listOf(MangaSortOrder.LATEST), cover = ".story-info-left img, .manga-info-pic img", imageReferer = true
        )
    }
}

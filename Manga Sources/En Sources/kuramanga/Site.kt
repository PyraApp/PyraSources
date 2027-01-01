package com.pyramanga.sources.kuramanga

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

private val layout = HtmlCatalogue(
    id = "kuramanga", name = "KuraManga", url = "https://kuramanga.com", language = "en", workPath = "",
    browse = { page, _ -> "/?page=$page" }, search = { page, query -> "/search?ajax=1&page=$page&name=$query" },
    cards = ".update-row:has(a.update-series-link)", chapters = ".chapter-list .chapter-item a[href]",
    pages = "#chapterImages img", title = "h1.manga-title", synopsis = ".summary-inner, .mp-synopsis",
    sorts = listOf(LATEST), next = "a[data-lu-next]:not(.is-disabled)"
)

class KuraMangaSource(client: OkHttpClient) : HtmlCatalogueSource(client, layout) {
    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        if (query.isBlank()) return Paginated(emptyList(), page, false)
        val body = fetchText("/search?ajax=1&page=$page&name=${encodeQueryParam(query)}", mapOf("X-Requested-With" to "XMLHttpRequest", "Accept" to "application/json"))
        val answer = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()?.takeIf { "data" in it } ?: throw structureChanged("Search did not return its JSON list")
        val works = answer.arr("data").filterIsInstance<JsonObject>().mapNotNull { row ->
            val slug = row.str("normalized_title").ifBlank { return@mapNotNull null }
            Manga(slug, id, row.str("title").trim(), row.str("thumb"), "$baseUrl/$slug", description = row.str("summary").takeUnless { it == "null" }.orEmpty(),
                genres = row.arr("genres").mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }, status = PageMetadata.statusOf(row.str("status")),
                isAdult = row.flag("is_adult"), contentLanguage = "en")
        }
        return Paginated(works, page, works.size >= 20)
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(KuraMangaSource(client))
}

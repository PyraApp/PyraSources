package com.pyramanga.sources.onma

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.Paginated
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class OnmaSource(client: OkHttpClient) : HtmlCatalogueSource(client, HtmlCatalogue(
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

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(OnmaSource(client))
}

package com.pyramanga.sources.lectorhub

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

private val layout = HtmlCatalogue(
    id = "lectorhub", name = "LectorHub", url = "https://lectorhub.j5z.xyz", language = "es", workPath = "manga",
    browse = { _, _ -> "/" }, search = null,
    cards = "a[href*='/manga/']:not(.hero-banner-link):has(img[alt])",
    novelLabel = "span:matchesOwn((?i)^\\s*novela?\\s*$)",
    chapters = "a[href^='/leer/']:not(.manga-primary-action)", pages = "#pagesContainer img.reader-page-image",
    synopsis = ".manga-summary-card p", next = "a[rel=next]",
    readerDom = "#pagesContainer .reader-page-shell[data-page]",
    documentBoundImagePath = "/api/imagen-capitulo",
    chapterLock = "[data-locked=1], [data-locked=true], [data-vip-only=1]", hasLockedChapters = true, imageReferer = true
)

class LectorHubSource(client: OkHttpClient) : HtmlCatalogueSource(client, layout) {
    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val address = workUrl(mangaUrlOrId)
        val document = fetchDocumentReusingRecent(address)
        // The row writes its number twice, once for wide screens and once for narrow ones. Its data names it once.
        val names = document.select("a[data-chapter-title]").associate { it.absUrl("href") to it.attr("data-chapter-title").trim() }
        val shown = super.getChapterList(mangaUrlOrId).map { row -> names[row.url]?.takeIf(String::isNotEmpty)?.let { row.copy(title = it.replaceFirstChar(Char::uppercase)) } ?: row }
        if (document.selectFirst("#loadMoreBtn, #loadMoreContainer") == null || shown.isEmpty()) return shown
        val work = WORK_NUMBER.find(document.html())?.groupValues?.drop(1)?.firstOrNull(String::isNotEmpty) ?: return shown
        val slug = shown.first().mangaId
        val rest = mutableListOf<Chapter>()
        var offset = shown.size
        while (true) {
            val body = fetchText("/api_capitulos_manga.php?manga_id=$work&offset=$offset&limit=100&orden=desc", mapOf("Referer" to address, "X-Requested-With" to "XMLHttpRequest"))
            val answer = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()?.takeIf { it.flag("success") } ?: throw structureChanged("The chapter list endpoint changed")
            val rows = answer.arr("chapters").filterIsInstance<JsonObject>()
            rest += rows.map { row ->
                val number = row.str("number")
                val url = "$baseUrl/leer/$slug/capitulo-$number"
                val locked = row.flag("is_locked") || row.flag("vip_only")
                Chapter(url, slug, id, row.str("title"), number.toFloatOrNull() ?: -1f, url, dateUpload = PublishedDate.parse(row.str("published_at")),
                    isLocked = locked, language = "es", unlockAtMillis = PublishedDate.parse(row.str("payment_until")).takeIf { locked && it > 0 })
            }
            val next = answer.int("next_offset") ?: (offset + rows.size)
            if (!answer.flag("has_more") || rows.isEmpty() || next <= offset) break
            offset = next
        }
        return (shown + rest).distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    private companion object { val WORK_NUMBER = Regex("""MANGA_ID\s*=\s*(\d+)|data-manga-id="(\d+)"""") }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(LectorHubSource(client))
}

package com.pyramanga.sources.rocksmanga

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient
import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.ChapterContent
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.Page
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class RocksMangaSource(client: OkHttpClient) : HtmlCatalogueSource(client, HtmlCatalogue(
    id = "rocksmanga", name = "Rocks Manga", url = "https://rocksmanga.com", language = "ar", workPath = "manga",
    browse = { page, _ -> "/browse?page=$page" }, search = { page, query -> "/browse?page=$page&search=$query" },
    cards = ".catalog-grid-compact a.poster[href^='/manga/']", chapters = "a.chapter-row-link[href]",
    pages = ".reader-area img.page-img.reader-page[data-page]", chapterTitle = ".chapter-title-text",
    title = ".manga-detail h1", cover = ".manga-detail .poster img", imageReferer = true
)) {
    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = chapterUrlOrId.toHttpUrlOrNull()?.takeIf { link ->
            link.isHttps && link.host == "rocksmanga.com" && link.port == 443 &&
                link.username.isEmpty() && link.password.isEmpty() && link.pathSegments.size == 4 &&
                link.pathSegments[0] == "manga" && link.pathSegments[2] == "chapter"
        }?.toString() ?: throw structureChanged("Invalid Rocks Manga chapter address")
        val document = fetchDocument(url)
        // The server HTML mounts only the first two pages and gives the browser the entire list in its reader state.
        val readerState = document.select("script").mapNotNull { script ->
            val code = script.data().trim().trimEnd(';')
            if (!code.startsWith("self.__next_f.push(") || !code.endsWith(')')) return@mapNotNull null
            val payload = parseArray(code.removePrefix("self.__next_f.push(").dropLast(1))
            (payload?.getOrNull(1) as? JsonPrimitive)?.content
        }.joinToString("")
        val chapter = readerState.lineSequence().filter { "\"page_sources\"" in it }.firstNotNullOfOrNull { line ->
            parseArray(line.substringAfter(':'))?.filterIsInstance<JsonObject>()?.firstNotNullOfOrNull { it.obj("chapter") }
        } ?: throw structureChanged("Rocks Manga reader state not found")
        val images = chapter.arr("pages").map { entry ->
            val path = (entry as? JsonPrimitive)?.content.orEmpty()
            imageOrigin.resolve(path)?.takeIf { link ->
                link.isHttps && link.host == imageOrigin.host && link.port == 443 &&
                    link.encodedPath.startsWith("/storage/chapters/")
            }?.toString().orEmpty()
        }
        if (images.isEmpty()) throw structureChanged("Rocks Manga reader pages not available")
        val headers = imageRequestHeaders(url)
        val pages = images.mapIndexedNotNull { index, image -> image.takeIf(String::isNotBlank)?.let { Page(index, url, it, headers) } }
        return ChapterContent(pages, images.size - pages.size, url)
    }

    private fun parseArray(payload: String): JsonArray? =
        runCatching { Json.parseToJsonElement(payload) as? JsonArray }.getOrNull()

    private companion object {
        val imageOrigin = "https://api.rocksmanga.com/".toHttpUrl()
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(RocksMangaSource(client))
}

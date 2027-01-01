package com.pyramanga.sources.wikisource

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder

private class Edition(val language: String, val name: String, val category: String, val stories: String)

private val editions = listOf(
    Edition("ar", "ويكي مصدر", "تصنيف:روايات", "تصنيف:قصص"),
    Edition("en", "Wikisource", "Category:Novels", "Category:Short stories")
)

/** Free books kept by Wikimedia. Titles are the identities, and every subpage of a book is a chapter. */
class WikisourceSource private constructor(client: OkHttpClient, private val edition: Edition) : HttpMangaSource(client), NovelSource {
    override val id = "wikisource-${edition.language}"
    override val name = edition.name
    override val baseUrl = "https://${edition.language}.wikisource.org"
    override val type = SourceType.API
    override val lang = listOf(edition.language)
    override val capabilities = SourceCapabilities(listOf(MangaSortOrder.DEFAULT), supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL)
    private val next = mutableMapOf<String, String>()

    override fun defaultHeaders() = mapOf("Referer" to "$baseUrl/", "Accept" to "application/json", "User-Agent" to "Pyra/1.0.0 (Android)")
    override suspend fun getGenres() = listOf(SourceGenre(edition.stories, edition.stories.substringAfter(':')))

    private suspend fun api(query: String): JsonObject =
        runCatching { Json.parseToJsonElement(fetchText("/w/api.php?format=json&formatversion=2&action=$query")) as? JsonObject }
            .getOrElse { if (it is SourceException) throw it else null } ?: throw structureChanged("Wikisource did not return JSON")

    private fun address(title: String) = "$baseUrl/wiki/" + URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("%2F", "/").replace("%3A", ":")
    private fun title(value: String) = URLDecoder.decode(value.substringAfter("/wiki/").replace("+", "%2B"), "UTF-8").replace('_', ' ')
    override fun workIdOf(url: String) = title(url)

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        val category = genreId ?: edition.category
        val from = if (page == 1) "" else synchronized(next) { next["$category|$page"] } ?: return Paginated(emptyList(), page, false)
        val answer = api("query&generator=categorymembers&gcmtype=page&gcmnamespace=0&gcmlimit=50&prop=pageimages&piprop=thumbnail&pithumbsize=400&pilimit=50&gcmtitle=" +
            encodeQueryParam(category) + if (from.isEmpty()) "" else "&gcmcontinue=${encodeQueryParam(from)}")
        val more = answer.obj("continue")?.str("gcmcontinue").orEmpty()
        if (more.isNotEmpty()) synchronized(next) { next["$category|${page + 1}"] = more }
        return Paginated(works(answer), page, more.isNotEmpty())
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        if (query.isBlank()) return Paginated(emptyList(), page, false)
        val answer = api("query&generator=search&gsrnamespace=0&gsrlimit=20&gsroffset=${(page - 1) * 20}&prop=pageimages&piprop=thumbnail&pithumbsize=400&gsrsearch=" +
            encodeQueryParam("intitle:\"${query.replace("\"", "")}\""))
        return Paginated(works(answer), page, answer.obj("continue") != null)
    }

    private fun works(answer: JsonObject) = answer.obj("query")?.arr("pages").orEmpty().filterIsInstance<JsonObject>()
        // A subpage is a chapter of the book above it.
        .map { it.str("title") to it.obj("thumbnail")?.str("source").orEmpty() }
        .map { (title, cover) -> title.substringBefore('/') to cover }.distinctBy { it.first }
        .map { (title, cover) -> Manga(title, id, title, cover, address(title), contentLanguage = edition.language, type = "novel") }

    private suspend fun page(title: String): org.jsoup.nodes.Document {
        val answer = api("parse&redirects=1&prop=text&disableeditsection=1&page=${encodeQueryParam(title)}")
        answer.obj("error")?.let { throw SourceException(SourceErrorKind.NOT_FOUND, id, it.str("info")) }
        return Jsoup.parse(answer.obj("parse")?.str("text").orEmpty(), address(title))
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val title = title(mangaUrlOrId)
        val document = page(title)
        val author = document.select("#ws-author, .ws-author, #header-author-text a, a[href*='/wiki/Author:'], a[href*='%D9%85%D8%A4%D9%84%D9%81:']").firstOrNull()?.text().orEmpty()
        val cover = document.select(".mw-parser-output img").firstOrNull { (it.attr("width").toIntOrNull() ?: 0) >= 100 }?.absUrl("src").orEmpty()
        val opening = NovelMarkup.blocks(document.body()).filterIsInstance<NovelBlock.Paragraph>().firstOrNull { it.text.length > 120 }?.text.orEmpty()
        return Manga(title, id, title, cover, address(title), author = author, description = opening.take(600), genres = listOf(edition.category.substringAfter(':')),
            status = MangaStatus.COMPLETED, type = "novel", contentLanguage = edition.language)
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val title = title(mangaUrlOrId)
        val titles = api("query&list=allpages&apnamespace=0&aplimit=500&apfilterredir=nonredirects&apprefix=${encodeQueryParam("$title/")}")
            .obj("query")?.arr("allpages").orEmpty().filterIsInstance<JsonObject>().map { it.str("title") }.toSet()
        // The contents page states the reading order. The API sorts "10" before "2".
        val listed = page(title).select("a[href^='/wiki/']").map { title(it.attr("href").substringBefore('#')) }.filter { it in titles }.distinct()
        val order = (listed + (titles - listed.toSet()).sortedWith(compareBy({ parseChapterNumber(it.substringAfter('/')).let { n -> if (n < 0) Float.MAX_VALUE else n } }, { it })))
            .ifEmpty { listOf(title) }
        return order.mapIndexed { index, chapter ->
            Chapter(address(chapter), title, id, chapter.substringAfter("$title/").replace('/', ' '), (index + 1).toFloat(), address(chapter), language = edition.language)
        }.asReversed().mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getText(chapterUrlOrId: String): NovelText {
        val title = title(chapterUrlOrId)
        val document = page(title)
        document.select("table, .mw-headline-number, #headertemplate, .headertemplate, #ws-data, .ws-header, .footertemplate, .licenseContainer, .toc, .navbox, .catlinks, .pagenum, .ws-pagenum").remove()
        val blocks = NovelMarkup.blocks(document.body())
        if (blocks.none { it is NovelBlock.Paragraph }) throw structureChanged("The chapter has no text")
        return NovelText(blocks, address(title), title.substringAfterLast('/'))
    }

    companion object {
        fun all(client: OkHttpClient) = editions.map { WikisourceSource(client, it) }
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = WikisourceSource.all(client)
}

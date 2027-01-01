package com.pyramanga.sources.rawkuma

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

/** Rawkuma library. Retain the legacy work and reader markup for existing links. */
class RawkumaSource(client: OkHttpClient) : HttpMangaSource(client) {
    override val id = "rawkuma"
    override val name = "Rawkuma"
    override val baseUrl = "https://rawkuma.net"
    override val type = SourceType.HTML
    override val lang = listOf("ja")
    override val capabilities = SourceCapabilities(
        sortOrders = listOf(MangaSortOrder.LATEST, MangaSortOrder.POPULAR, MangaSortOrder.ALPHABETICAL, MangaSortOrder.DEFAULT),
        supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL,
        genreFilterOrders = listOf(MangaSortOrder.DEFAULT), hasLockedChapters = true
    )
    private val json = Json { ignoreUnknownKeys = true }

    override fun imageRequestHeaders(pageUrl: String) = mapOf("Referer" to "$baseUrl/", "Origin" to baseUrl)

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(page > 0 && sortOrder in capabilities.sortOrders)
        if (genreId != null) {
            require(sortOrder == MangaSortOrder.DEFAULT && genreId.matches(Regex("[a-zA-Z0-9-]+")))
            return parseMangaList(fetchDocument("/genre/$genreId?page=$page"), page)
        }
        val sort = when (sortOrder) {
            MangaSortOrder.POPULAR -> "popular"
            MangaSortOrder.ALPHABETICAL -> "title"
            else -> "newest"
        }
        return parseMangaList(fetchDocument("/library?sort=$sort&page=$page"), page)
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        require(page > 0)
        return parseMangaList(fetchDocument("/library?q=${encodeQueryParam(query)}&page=$page"), page)
    }

    override suspend fun getGenres(): List<SourceGenre> = fetchDocument("/").select("a[href*=/genre/]")
        .mapNotNull { link ->
            val slug = link.absUrl("href").toHttpUrlOrNull()?.pathSegments?.filter(String::isNotBlank)?.lastOrNull()
            val title = link.text().trim()
            if (slug.isNullOrBlank() || title.isBlank()) null else SourceGenre(slug, title)
        }.distinctBy { it.id }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga = parseMangaDetails(fetchDocumentReusingRecent(workUrl(mangaUrlOrId)))

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val url = workUrl(mangaUrlOrId)
        return parseChapters(fetchDocumentReusingRecent(url), url)
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = chapterUrlOrId.toHttpUrlOrNull()?.toString() ?: throw structureChanged("Rawkuma chapter requires its public URL")
        return parseChapterContent(fetchDocument(url), url)
    }

    fun parseMangaList(document: Document, page: Int): Paginated<Manga> {
        val content = document.selectFirst("main") ?: document.body()
        val works = linkedMapOf<String, Manga>()
        content.select("a[href]").forEach { anchor ->
            val url = anchor.absUrl("href").toHttpUrlOrNull() ?: return@forEach
            val segments = url.pathSegments.filter(String::isNotBlank)
            if (url.host != "rawkuma.net" || segments.size != 2 || segments[0] !in setOf("manga", "series")) return@forEach
            val image = anchor.selectFirst("img") ?: return@forEach
            val cover = image.absUrl("src").ifBlank { image.absUrl("data-src") }
            val title = anchor.closest(".v17LatestCard")?.selectFirst(".v17LatestTitle")?.text().orEmpty()
                .ifBlank { anchor.attr("title") }.ifBlank { image.attr("alt") }.trim()
            if (cover.isBlank() || title.isBlank()) throw structureChanged("Incomplete Rawkuma catalogue work")
            val key = segments[1]
            works.putIfAbsent(key, Manga(key, id, title, cover, url.toString(), contentLanguage = "ja"))
        }
        if (works.isEmpty() && !Regex("no (?:results|manga|series)|nothing found", RegexOption.IGNORE_CASE).containsMatchIn(content.text()))
            throw structureChanged("Rawkuma catalogue structure is missing")
        val next = document.select("a[href]").any { link ->
            val url = link.absUrl("href").toHttpUrlOrNull()
            (url?.queryParameter("the_page") ?: url?.queryParameter("page"))?.toIntOrNull()?.let { it > page } == true
        } || document.select("[hx-post], [hx-get]").any { element ->
            val url = (element.attr("hx-post").ifBlank { element.attr("hx-get") }).toHttpUrlOrNull()
            url?.queryParameter("page")?.toIntOrNull()?.let { it > page } == true
        } || document.select("button[onclick]").any { button ->
            Regex("addSingularFilter.*?['\"]page['\"]\\s*,\\s*['\"](\\d+)['\"]")
                .find(button.attr("onclick"))?.groupValues?.get(1)?.toIntOrNull()?.let { it > page } == true
        }
        return Paginated(works.values.toList(), page, next)
    }

    fun parseMangaDetails(document: Document): Manga {
        val coverNode = document.selectFirst(".mangaDetailCover img")
        if (coverNode != null) {
            val key = workSlug(document.location())
            val title = document.selectFirst("main h1")?.text().orEmpty()
            val cover = coverNode.sourceImage()
            if (key.isBlank() || title.isBlank() || cover.isBlank()) throw structureChanged("Incomplete Rawkuma details")
            val genres = document.select(".mangaGenreBtn").eachText().distinct()
            return Manga(key, id, title, cover, workUrl(key),
                description = document.select(".mangaSynopsis").eachText().distinct().joinToString("\n"),
                genres = genres, isAdult = genres.any { it.equals("adult", true) || it.equals("hentai", true) },
                contentLanguage = "ja")
        }
        val data = document.select("script[type=application/ld+json]").mapNotNull { script ->
            runCatching { json.parseToJsonElement(script.data()) as? JsonObject }.getOrNull()
        }.firstOrNull { item ->
            item.str("@type") in setOf("ComicSeries", "CreativeWorkSeries") ||
                item.arr("@type").any { (it as? JsonPrimitive)?.content in setOf("ComicSeries", "CreativeWorkSeries") }
        }
        val article = document.selectFirst("article[itemprop=itemReviewed]") ?: throw structureChanged("Rawkuma work information is missing")
        val title = data?.str("name").orEmpty().ifBlank { article.selectFirst("h1[itemprop=name]")?.text().orEmpty() }
        val cover = data?.str("image").orEmpty().ifBlank { data?.obj("image")?.str("url").orEmpty() }
            .ifBlank { article.selectFirst("[itemprop=image] img")?.absUrl("src").orEmpty() }
        val url = data?.str("url").orEmpty().ifBlank { document.location() }
        val key = workSlug(url)
        if (title.isBlank() || cover.isBlank() || key.isBlank()) throw structureChanged("Incomplete Rawkuma details")
        val description = article.select("[itemprop=description]").maxByOrNull { it.text().length }?.text().orEmpty()
        val genres = data?.arr("genre")?.mapNotNull { (it as? JsonPrimitive)?.content } ?: article.select("[itemprop=genre]").map { it.text() }
        val state = when (data?.str("creativeWorkStatus")?.lowercase()) {
            "ongoing" -> MangaStatus.ONGOING
            "completed" -> MangaStatus.COMPLETED
            "hiatus" -> MangaStatus.HIATUS
            "cancelled", "dropped" -> MangaStatus.CANCELLED
            else -> MangaStatus.UNKNOWN
        }
        val rating = data?.obj("aggregateRating")
        return Manga(key, id, title, resolveUrl(cover), workUrl(key), author = data?.obj("author")?.str("name").orEmpty(),
            artist = data?.obj("illustrator")?.str("name").orEmpty(), description = description, genres = genres, status = state,
            rating = rating?.double("ratingValue")?.toFloat()?.takeIf { it.isFinite() && it in 0f..10f }, ratingCount = rating?.int("ratingCount"),
            isAdult = genres.any { it.equals("adult", true) || it.equals("hentai", true) },
            alternativeTitles = data?.str("alternateName")?.split(',')?.map(String::trim)?.filter(String::isNotBlank).orEmpty(),
            lastUpdated = parseIsoInstant(data?.str("dateModified")),
            type = article.select("h4").firstOrNull { it.text().trim().equals("Type", true) }?.parent()?.selectFirst("p")?.text().orEmpty().lowercase(),
            contentLanguage = "ja")
    }

    fun parseChapters(document: Document, mangaUrl: String): List<Chapter> {
        val rows = document.select(".chapterRowV11")
        if (rows.isNotEmpty()) {
            val slug = workSlug(mangaUrl)
            return rows.mapIndexed { index, row ->
                val link = row.selectFirst("a.chapterMainLink[href]") ?: throw structureChanged("Missing chapter link")
                val url = link.absUrl("href").toHttpUrlOrNull()
                    ?: throw structureChanged("Invalid Rawkuma chapter")
                val parts = url.pathSegments.filter(String::isNotBlank)
                if (!url.isHttps || url.host != "rawkuma.net" || parts.size != 4 ||
                    parts.take(3) != listOf("series", slug, "chapter")) throw structureChanged("Unexpected chapter link")
                val title = link.text()
                val locked = row.selectFirst("[data-locked=true], .locked, .vip-only") != null
                Chapter(url.encodedPath, slug, id, title, parseChapterNumber(title), url.toString(),
                    isLocked = locked, unlockAtMillis = row.chapterDeadline().takeIf { locked },
                    language = "ja", sourceOrder = index)
            }.distinctBy(Chapter::id)
        }
        val container = document.selectFirst("#chapter-list") ?: throw structureChanged("Rawkuma chapter list is missing")
        val mangaId = workSlug(mangaUrl)
        return container.select("[data-chapter-number]").mapIndexed { index, element ->
            val link = element.selectFirst("a[href]") ?: throw structureChanged("Rawkuma chapter URL is missing")
            val url = link.absUrl("href")
            val key = url.toHttpUrlOrNull()?.pathSegments?.filter(String::isNotBlank)?.lastOrNull().orEmpty()
            val number = element.attr("data-chapter-number").toFloatOrNull()?.takeIf { it.isFinite() } ?: -1f
            val title = link.select("span").firstOrNull { it.text().startsWith("Chapter", true) }?.text()
                ?: link.text().substringBefore(element.selectFirst("time")?.text().orEmpty().ifBlank { "\u0000" }).trim()
            if (key.isBlank() || title.isBlank()) throw structureChanged("Incomplete Rawkuma chapter")
            val locked = element.select("[data-locked=true], [data-premium=true], .fa-lock, .lucide-lock").isNotEmpty()
            Chapter(key, mangaId, id, title, number, url, dateUpload = parseIsoInstant(element.selectFirst("time[datetime]:not([data-unlock])")?.attr("datetime")),
                isLocked = locked, unlockAtMillis = element.chapterDeadline().takeIf { locked },
                language = "ja", sourceOrder = index)
        }
    }

    fun parseChapterContent(document: Document, chapterUrl: String): ChapterContent {
        val content = document.selectFirst("section[data-image-data]")
        val images = content?.select("img") ?: document.select(".readerPages .readerPageBox img.readerPage")
        if (images.isEmpty()) {
            val message = (content ?: document.selectFirst("main") ?: document.body()).text()
            if (Regex("(?:this|premium) chapter (?:is |requires |locked)|unlock (?:this|the) chapter", RegexOption.IGNORE_CASE).containsMatchIn(message))
                throw SourceException(SourceErrorKind.LOCKED, id, "Rawkuma requires access to this chapter")
            throw structureChanged("Rawkuma returned no reader images")
        }
        val pages = images.mapIndexedNotNull { index, image ->
            val url = image.sourceImage()
            if (url.toHttpUrlOrNull()?.isHttps != true) return@mapIndexedNotNull null
            Page(index, chapterUrl, url, imageRequestHeaders(chapterUrl))
        }
        return ChapterContent(pages, images.size - pages.size, chapterUrl)
    }

    private fun workUrl(value: String): String {
        val slug = workSlug(value)
        if (slug.isBlank() || '/' in slug || slug == "." || slug == "..") throw structureChanged("Invalid Rawkuma work")
        return requireNotNull(baseUrl.toHttpUrlOrNull()).newBuilder().addPathSegment("series").addPathSegment(slug).build().toString()
    }

    private fun workSlug(value: String): String {
        val url = value.toHttpUrlOrNull() ?: return value.trim().trim('/')
        val parts = url.pathSegments.filter(String::isNotBlank)
        return if (url.isHttps && url.host == "rawkuma.net" && parts.size == 2 && parts[0] in setOf("manga", "series"))
            parts[1] else ""
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(RawkumaSource(client))
}

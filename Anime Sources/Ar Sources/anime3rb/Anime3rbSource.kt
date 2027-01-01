package com.pyramanga.sources.anime3rb

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * The episode page already names every quality and its size, so the list needs that one page.
 * The player page is opened only for the quality the viewer picks, because its addresses expire.
 */
class Anime3rbSource(client: OkHttpClient) : HttpMangaSource(client), AnimeSource {
    override val id = "anime3rb"
    override val name = "Anime3rb"
    override val baseUrl = "https://anime3rb.com"
    override val type = SourceType.HTML
    override val lang = listOf("ar")
    override val capabilities = SourceCapabilities(
        listOf(MangaSortOrder.NEWEST, MangaSortOrder.POPULAR, MangaSortOrder.ALPHABETICAL),
        supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL)

    private val genres = linkedMapOf("action" to "أكشن", "adventure" to "مغامرة", "comedy" to "كوميديا", "drama" to "دراما", "fantasy" to "خيال",
        "urban-fantasy" to "خيال حضري", "mystery" to "غموض", "suspense" to "تشويق", "romance" to "رومانسي", "sci-fi" to "خيال علمي", "sports" to "رياضي")

    override suspend fun getGenres() = genres.map { (id, name) -> SourceGenre(id, name) }

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        val order = when (sortOrder) {
            MangaSortOrder.POPULAR -> "sort_by=rate&sort_dir=desc"
            MangaSortOrder.ALPHABETICAL -> "sort_by=name&sort_dir=asc"
            else -> "sort_by=addition_date&sort_dir=desc"
        }
        val list = genreId?.takeIf(genres::containsKey)?.let { "/genre/$it" } ?: "/titles/list"
        val document = fetchDocument("$list?$order&page=$page")
        val works = works(document)
        if (works.isEmpty() && page == 1) throw structureChanged("No title card in the catalogue")
        return Paginated(works, page, hasNext(document, page))
    }

    /** The site protects its search page. The app then shows the site's own check in its browser. */
    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        if (query.isBlank()) return Paginated(emptyList(), page, false)
        val document = fetchDocument("/search?q=${encodeQueryParam(query)}&page=$page")
        return Paginated(works(document), page, hasNext(document, page))
    }

    internal fun works(document: Document): List<Manga> =
        document.select("main a[href*=/titles/], .search-results a[href*=/titles/]").groupBy { slug(it.absUrl("href")) }
            .mapNotNull { (slug, links) ->
                val cover = links.firstNotNullOfOrNull { it.selectFirst("img[src]") } ?: return@mapNotNull null
                val title = links.firstNotNullOfOrNull { it.selectFirst("h2, h3, h4")?.text()?.trim()?.takeIf(String::isNotEmpty) }
                    ?: cover.attr("alt").removePrefix("بوستر").trim()
                if (slug == null || title.isEmpty()) return@mapNotNull null
                val card = links.first().closest(".title-card") ?: links.last()
                Manga(slug, id, title, cover.absUrl("src"), "$baseUrl/titles/$slug",
                    description = card.selectFirst(".synopsis")?.text().orEmpty(), genres = card.select(".genres span").eachText().distinct(),
                    rating = rating(card), type = "anime", contentLanguage = "ar")
            }

    private fun rating(card: Element): Float? = card.select(".badge").firstOrNull { it.selectFirst(".sr-only")?.text() == "التقييم" }
        ?.ownText()?.trim()?.toFloatOrNull()?.takeIf { it in 0.1f..10f }

    private fun hasNext(document: Document, page: Int) =
        document.select("[wire:click]").any { "gotoPage(${page + 1}," in it.attr("wire:click") || "nextPage" in it.attr("wire:click") } ||
            document.selectFirst("a[rel=next], a[href*='page=${page + 1}']") != null

    private fun slug(url: String): String? =
        Regex("/(?:titles|episode)/([^/?#]+)").find(url)?.groupValues?.get(1)?.takeUnless { it == "list" }

    override fun workIdOf(url: String) = slug(url)
    private fun titleUrl(value: String) = "$baseUrl/titles/${slug(value) ?: value.trim('/')}"

    /** The site describes each title in schema.org data, which a redesign rarely touches. */
    private fun record(document: Document): JsonObject? = document.select("script[type=application/ld+json]").firstNotNullOfOrNull { script ->
        val graph = runCatching { Json.parseToJsonElement(script.data()) as? JsonObject }.getOrNull()?.arr("@graph") ?: return@firstNotNullOfOrNull null
        graph.filterIsInstance<JsonObject>().firstOrNull { it.str("@id").endsWith("#title") }
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val url = titleUrl(mangaUrlOrId)
        val document = fetchDocumentReusingRecent(url)
        val record = record(document) ?: throw structureChanged("The title page has no description record")
        val facts = document.select("tr").mapNotNull { row ->
            row.select("td").takeIf { it.size == 2 }?.let { it[0].text().trim().trimEnd(':') to it[1].text().trim() }
        }.toMap()
        return Manga(slug(url)!!, id, record.str("name").ifBlank { throw structureChanged("The title has no name") }, record.str("image"), url,
            author = record.arr("productionCompany").filterIsInstance<JsonObject>().joinToString(", ") { it.str("name") }.ifBlank { facts["الاستديو"].orEmpty() },
            description = record.str("description"), genres = texts(record, "genre"),
            status = when {
                "قيد البث" in facts["الحالة"].orEmpty() -> MangaStatus.ONGOING
                Regex("مكتمل|انتهى|منتهي").containsMatchIn(facts["الحالة"].orEmpty()) -> MangaStatus.COMPLETED
                else -> MangaStatus.UNKNOWN
            },
            rating = document.selectFirst("main h1")?.parents()?.firstNotNullOfOrNull { rating(it) },
            lastUpdated = PublishedDate.parse(record.str("datePublished")), alternativeTitles = texts(record, "alternateName"),
            type = "anime", contentLanguage = "ar")
    }

    private fun texts(record: JsonObject, field: String): List<String> = when (val value = record[field]) {
        is JsonArray -> value.filterIsInstance<JsonPrimitive>().map { it.content }
        is JsonPrimitive -> listOf(value.content)
        else -> emptyList()
    }.filter(String::isNotBlank).distinct()

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val url = titleUrl(mangaUrlOrId)
        val slug = slug(url)!!
        val document = fetchDocumentReusingRecent(url)
        val episodes = LinkedHashMap<String, String>()
        document.select(".video-list a[href*='/episode/$slug/']").forEach { link ->
            val number = link.absUrl("href").substringAfterLast('/')
            val about = link.selectFirst(".video-data p")?.text()?.trim().orEmpty()
            episodes[number] = listOf("الحلقة $number", about).filter(String::isNotEmpty).joinToString(" · ")
        }
        // The record lists the same episodes, so a changed layout does not hide them.
        record(document)?.arr("episode")?.filterIsInstance<JsonObject>()?.forEach { episode ->
            val number = episode.str("url").substringAfterLast('/')
            if (number.isNotEmpty()) episodes.putIfAbsent(number, episode.str("name").ifBlank { "الحلقة $number" })
        }
        if (episodes.isEmpty() && record(document) == null) throw structureChanged("No episode on the title page")
        return episodes.entries.map { (number, title) ->
            Chapter("$slug/$number", slug, id, title, parseChapterNumber(number), "$baseUrl/episode/$slug/$number", language = "ar")
        }.sortedByDescending { it.number }.mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    private fun episodeUrl(value: String) = if ("/episode/" in value) resolveUrl(value) else "$baseUrl/episode/${value.trim('/')}"

    override suspend fun getServers(episodeUrlOrId: String): List<VideoServer> {
        val document = fetchDocumentReusingRecent(episodeUrl(episodeUrlOrId))
        val listed = servers(document)
        if (listed.isNotEmpty()) return listed
        // An episode without a download box still has a player, whose page is a few kilobytes of text.
        val streams = streams(document) ?: throw structureChanged("The episode page has neither qualities nor a player")
        return streams.map { VideoServer(it.id, name, it.label, it.height) }
            .ifEmpty { throw SourceException(SourceErrorKind.NOT_FOUND, id, "This episode has no video yet") }
    }

    internal fun servers(document: Document): List<VideoServer> = document.select("a[href*=/download/]").mapNotNull { link ->
        val label = link.parent()?.selectFirst("label")?.text() ?: return@mapNotNull null
        val quality = Regex("\\[([^\\]]+)]").find(label)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
        val key = link.absUrl("href").substringAfter("/download/").substringBefore('?')
        // HEVC exists only as a protected download, which the site hands to a real browser.
        VideoServer(key, name, quality, Regex("(\\d{3,4})p").find(quality)?.groupValues?.get(1)?.toInt(), size(link.text()),
            VideoVersion.SUB, opensInBrowser = "HEVC" in quality.uppercase())
    }.distinctBy { it.id }.sortedWith(compareBy<VideoServer> { it.opensInBrowser }.thenByDescending { it.height ?: 0 })

    internal fun size(text: String): Long? {
        val (amount, unit) = Regex("([\\d.]+)\\s*(كيلوبايت|ميغابايت|غيغابايت|جيجابايت)").find(text)?.destructured ?: return null
        val scale = when (unit) { "كيلوبايت" -> 1L shl 10; "ميغابايت" -> 1L shl 20; else -> 1L shl 30 }
        return amount.toDoubleOrNull()?.let { (it * scale).toLong() }
    }

    internal class Stream(val id: String, val url: String, val label: String, val height: Int?)

    private suspend fun streams(document: Document): List<Stream>? {
        val player = document.select("[wire:snapshot]").firstNotNullOfOrNull { element ->
            runCatching { Json.parseToJsonElement(element.attr("wire:snapshot")) as? JsonObject }.getOrNull()?.obj("data")?.str("video_url")?.takeIf(String::isNotBlank)
        } ?: return null
        return parseStreams(fetchText(player))
    }

    internal fun parseStreams(page: String): List<Stream> {
        val list = Regex("video_sources\\s*=\\s*(\\[.*?])\\s*;", RegexOption.DOT_MATCHES_ALL).findAll(page).map { it.groupValues[1] }.lastOrNull { it != "[]" } ?: return emptyList()
        val rows = runCatching { Json.parseToJsonElement(list) as? JsonArray }.getOrNull() ?: throw structureChanged("The player lists no readable quality")
        // Paid qualities arrive without an address. They are the site's to sell, so they are left out.
        return rows.filterIsInstance<JsonObject>().filter { it.str("src").startsWith("https://") && it.str("premium") != "true" }.map {
            Stream(it.str("src").substringBefore('?').substringAfterLast('/'), it.str("src"), it.str("label"), it.str("res").toIntOrNull())
        }
    }

    override suspend fun openServer(episodeUrlOrId: String, server: VideoServer): VideoAccess {
        val url = episodeUrl(episodeUrlOrId)
        if (server.opensInBrowser) return VideoAccess.Page(url)
        val streams = streams(fetchDocumentReusingRecent(url)) ?: throw structureChanged("The episode page has no player")
        val stream = streams.firstOrNull { it.id == server.id } ?: streams.firstOrNull { it.height != null && it.height == server.height }
            ?: return VideoAccess.Page(url)
        return VideoAccess.Stream(VideoStream(stream.url, stream.label, stream.height, mapOf("Referer" to "https://video.vid3rb.com/"), mimeType = "video/mp4"))
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(Anime3rbSource(client))
}

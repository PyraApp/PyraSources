package com.pyramanga.sources.witanime

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

/**
 * Servers and qualities come from one small list. The site opens a server only for a viewer who is present
 * on its watch page, so playback always happens there, in the browser engine.
 */
class WitAnimeSource(client: OkHttpClient) : HttpMangaSource(client), AnimeSource {
    override val id = "witanime"
    override val name = "WitAnime"
    override val baseUrl = "https://witanime.site"
    override val type = SourceType.HTML
    override val lang = listOf("ar")
    override val capabilities = SourceCapabilities(
        listOf(MangaSortOrder.POPULAR, MangaSortOrder.ALPHABETICAL),
        supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL)

    @Volatile private var genres: List<SourceGenre> = emptyList()

    override suspend fun getGenres(): List<SourceGenre> = genres.ifEmpty {
        fetchDocument("/browse").select("input[data-genre-name][value]").map { SourceGenre(it.attr("value"), it.attr("data-genre-name")) }
            .distinctBy { it.id }.also { genres = it }
    }

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        val order = if (sortOrder == MangaSortOrder.ALPHABETICAL) "A-Z" else "Most Viewed"
        val genre = genreId?.let { "&${encodeQueryParam("genres[0]")}=${encodeQueryParam(it)}" }.orEmpty()
        val document = fetchDocument((if (page > 1) "/browse/page/$page" else "/browse") + "?sort=${encodeQueryParam(order)}$genre")
        val works = works(document)
        if (works.isEmpty() && page == 1 && genreId == null) throw structureChanged("No title card in the catalogue")
        return Paginated(works, page, hasNext(document, page))
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        if (query.isBlank()) return Paginated(emptyList(), page, false)
        val document = fetchDocument("/search?q=${encodeQueryParam(query)}&page=$page")
        return Paginated(works(document), page, hasNext(document, page))
    }

    private val address = Regex("/(?:watch/)?(anime|movie)/([^/?#]+)")

    /** Series and films have separate address spaces, so the identity keeps the difference. */
    override fun workIdOf(url: String): String? = address.find(url)?.destructured?.let { (kind, slug) -> if (kind == "movie") "movie/$slug" else slug }
        ?: Regex("/watch/([^/?#]+)/").find(url)?.groupValues?.get(1)
    private fun titleUrl(value: String): String {
        val key = if (value.startsWith("http") || value.startsWith("/")) workIdOf(value) ?: value.trim('/') else value.trim('/')
        return if (key.startsWith("movie/")) "$baseUrl/$key" else "$baseUrl/anime/$key"
    }

    internal fun works(document: Document): List<Manga> = document.select("main a[data-preview][href]").mapNotNull { card ->
        val url = card.absUrl("href")
        val key = workIdOf(url) ?: return@mapNotNull null
        val title = card.selectFirst("h2, h3, h4")?.text()?.trim().orEmpty().ifEmpty { card.selectFirst("img")?.attr("alt").orEmpty() }
        if (title.isEmpty()) return@mapNotNull null
        Manga(key, id, title, card.selectFirst("img[src]")?.absUrl("src").orEmpty(), titleUrl(key),
            rating = card.select("h3 ~ div span").firstNotNullOfOrNull { it.ownText().trim().toFloatOrNull()?.takeIf { value -> value in 0.1f..10f } },
            type = "anime", contentLanguage = "ar")
    }.distinctBy { it.id }

    private fun hasNext(document: Document, page: Int) = document.selectFirst("a[rel=next], a[href$='/page/${page + 1}'], a[href*='page=${page + 1}'], a[href*='/page/${page + 1}?']") != null

    private fun record(document: Document): JsonObject? = document.select("script[type=application/ld+json]").firstNotNullOfOrNull { script ->
        runCatching { Json.parseToJsonElement(script.data()) as? JsonObject }.getOrNull()?.takeIf { it.str("@type") in setOf("TVSeries", "Movie") }
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val url = titleUrl(mangaUrlOrId)
        val document = fetchDocumentReusingRecent(url)
        val record = record(document)
        val heading = document.selectFirst("main h1") ?: throw structureChanged("The title page has no heading")
        val facts = document.select("main div > span + p").associate { it.previousElementSibling()!!.text().trim() to it.text().trim() }
        val badges = heading.parent()?.select("> div span").orEmpty()
        val poster = document.select("main img[alt]").firstOrNull { it.attr("alt") == heading.text() }?.absUrl("src")
        return Manga(workIdOf(url)!!, id, record?.str("name")?.ifBlank { null } ?: heading.text(), poster ?: record?.str("image").orEmpty(), url,
            author = facts["الاستوديو"].orEmpty().ifEmpty { record?.obj("productionCompany")?.str("name").orEmpty() },
            description = record?.str("description")?.ifBlank { null } ?: heading.parent()?.select("> p")?.lastOrNull()?.text().orEmpty(),
            genres = record?.arr("genre").orEmpty().filterIsInstance<kotlinx.serialization.json.JsonPrimitive>().map { it.content },
            status = when {
                badges.any { "مكتمل" in it.text() } || workIdOf(url)!!.startsWith("movie/") -> MangaStatus.COMPLETED
                badges.any { Regex("مستمر|يعرض|يبث").containsMatchIn(it.text()) } -> MangaStatus.ONGOING
                else -> MangaStatus.UNKNOWN
            },
            rating = badges.firstNotNullOfOrNull { it.ownText().trim().toFloatOrNull()?.takeIf { value -> value in 0.1f..10f } },
            alternativeTitles = listOfNotNull(record?.str("alternateName")?.takeIf(String::isNotBlank)), type = "anime", contentLanguage = "ar")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val url = titleUrl(mangaUrlOrId)
        val key = workIdOf(url)!!
        val document = fetchDocumentReusingRecent(url)
        if (key.startsWith("movie/")) {
            if (document.selectFirst("a[href*='/watch/$key']") == null) return emptyList()
            return listOf(Chapter(key, key, id, "الفيلم", 1f, "$baseUrl/watch/$key", language = "ar", sourceOrder = 0))
        }
        val numbers = document.select("a[href*='/watch/$key/']").map { it.absUrl("href").substringBefore('?').substringAfterLast('/') }
            .filter { it.toFloatOrNull() != null }.distinct()
        if (numbers.isEmpty() && record(document) == null) throw structureChanged("No episode on the title page")
        return numbers.map { Chapter("$key/$it", key, id, "الحلقة $it", it.toFloat(), "$baseUrl/watch/$key/$it", language = "ar") }
            .sortedByDescending { it.number }.mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    private fun watchUrl(value: String) = if ("/watch/" in value) resolveUrl(value).substringBefore('?').trimEnd('/') else "$baseUrl/watch/${value.trim('/')}"

    /** The same two requests the watch page makes before anything plays: the page, then its server list. */
    override suspend fun getServers(episodeUrlOrId: String): List<VideoServer> {
        val url = watchUrl(episodeUrlOrId)
        val document = fetchDocument(url)
        val token = document.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: throw structureChanged("The watch page has no request token")
        val list = fetchText("$url/sources", mapOf("Accept" to "application/json", "X-CSRF-TOKEN" to token, "Referer" to url), postForm = emptyMap())
        return servers(list).ifEmpty { throw SourceException(SourceErrorKind.NOT_FOUND, id, "This episode has no server yet") }
    }

    internal fun servers(json: String): List<VideoServer> {
        val players = runCatching { (Json.parseToJsonElement(json) as? JsonObject)?.obj("players") }.getOrNull() ?: throw structureChanged("The server list is not readable")
        return players.keys.sortedBy { QUALITIES.indexOf(it).let { place -> if (place < 0) QUALITIES.size else place } }.flatMap { quality ->
            players.arr(quality).filterIsInstance<JsonObject>().mapNotNull { row ->
                val label = row.str("label").ifBlank { return@mapNotNull null }
                val version = when (row.str("version")) { "sub" -> VideoVersion.SUB; "dub" -> VideoVersion.DUB; else -> null }
                VideoServer("$quality|$label|${row.str("version")}", label, quality, HEIGHTS[quality], version = version, opensInBrowser = true)
            }
        }.distinctBy { it.id }
    }

    override suspend fun openServer(episodeUrlOrId: String, server: VideoServer): VideoAccess = VideoAccess.Page(watchUrl(episodeUrlOrId))

    private companion object {
        val HEIGHTS = mapOf("4K" to 2160, "FHD" to 1080, "HD" to 720, "SD" to 480)
        val QUALITIES = HEIGHTS.keys.toList()
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(WitAnimeSource(client))
}

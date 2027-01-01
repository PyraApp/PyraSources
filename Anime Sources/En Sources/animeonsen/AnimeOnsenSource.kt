package com.pyramanga.sources.animeonsen

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

/**
 * The site fills its pages in the visitor's browser, so they are read there, exactly as they are shown. Nothing of the
 * visitor's session leaves the browser, and an episode plays in the site's own player.
 */
class AnimeOnsenSource(client: OkHttpClient) : HttpMangaSource(client), AnimeSource, DesktopSite {
    override val id = "animeonsen"
    override val name = "AnimeOnsen"
    override val baseUrl = "https://www.animeonsen.xyz"
    override val type = SourceType.HTML
    override val lang = listOf("en")
    override val capabilities = SourceCapabilities(listOf(MangaSortOrder.LATEST), supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL)

    @Volatile private var genres: List<SourceGenre> = emptyList()

    override suspend fun getGenres(): List<SourceGenre> = genres.ifEmpty {
        // The list of genres is part of the page itself.
        fetchDocument("/genres").select(".content-genres a[href^=/genre/][title]").map { SourceGenre(it.attr("href").substringAfterLast('/'), it.attr("title")) }.distinctBy { it.id }.also { genres = it }
    }

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        val works = works(fetchRendered(if (genreId == null) "/" else "/genre/${genreId.trim('/')}", LIST, CARD, page * SIZE))
        if (works.isEmpty() && page == 1) throw structureChanged("No title in the catalogue")
        return Paginated(works.drop((page - 1) * SIZE).take(SIZE), page, works.size >= page * SIZE)
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> =
        if (query.isBlank() || page > 1) Paginated(emptyList(), page, false) else Paginated(works(fetchRendered("/search/${encodeQueryParam(query.trim()).replace("+", "%20")}", LIST, CARD)), page, false)

    /** A card has a title and a picture. The address of the picture names the work. */
    internal fun works(document: Document): List<Manga> = document.select(CARD).mapNotNull { card ->
        val picture = card.selectFirst("img[src*='/image/']")?.attr("src") ?: return@mapNotNull null
        val key = picture.substringBefore('?').trimEnd('/').substringAfterLast('/')
        val title = card.attr("title").ifBlank { card.selectFirst("span")?.text().orEmpty() }.trim()
        if (title.isEmpty() || !Regex("[A-Za-z0-9]{8,}").matches(key)) null else Manga(key, id, title, picture, workUrl(key), type = "anime", contentLanguage = "en", originalLanguage = "ja")
    }.distinctBy { it.id }

    override fun workIdOf(url: String): String? = Regex("/(?:details|watch)/([A-Za-z0-9]+)").find(url)?.groupValues?.get(1)
    private fun workUrl(value: String) = "$baseUrl/details/${workIdOf(value) ?: value.trim('/')}"

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val url = workUrl(mangaUrlOrId)
        val page = work(url)
        val info = page.selectFirst(".content-metadata") ?: throw structureChanged("The title page has no information")
        val titles = info.select(".title > span").map { it.text().trim() }.filter(String::isNotEmpty)
        val title = titles.firstOrNull() ?: throw structureChanged("The title page has no title")
        val spoken = page.select(".content-languages img[title]").map { it.attr("title") }
        return Manga(workIdOf(url)!!, id, title, page.selectFirst(".content-image img[src]")?.attr("src").orEmpty(), url,
            description = info.selectFirst(".description")?.wholeText()?.trim().orEmpty() + if (spoken.isEmpty()) "" else "\n\nSubtitles: ${spoken.joinToString(", ")}",
            genres = info.select(".genres a").map { it.text().trim() }, rating = info.selectFirst(".score")?.text()?.trim()?.toFloatOrNull()?.takeIf { it > 0 },
            status = info.selectFirst(".status")?.text().orEmpty().let { if ("Finished" in it) MangaStatus.COMPLETED else if ("Airing" in it) MangaStatus.ONGOING else MangaStatus.UNKNOWN },
            alternativeTitles = titles.drop(1).filter { it != title }, type = "anime", contentLanguage = "en", originalLanguage = "ja")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val url = workUrl(mangaUrlOrId)
        val key = workIdOf(url)!!
        return work(url).select("a[href*='episode=']").mapNotNull { link ->
            val number = Regex("[?&]episode=([\\d.]+)").find(link.attr("href"))?.groupValues?.get(1) ?: return@mapNotNull null
            Chapter("$key/$number", key, id, link.attr("title").ifBlank { link.attr("aria-label") }.ifBlank { "Episode $number" }, number.toFloatOrNull() ?: 0f, "$baseUrl/watch/$key?episode=$number", language = "en")
        }.distinctBy { it.id }.sortedByDescending { it.number }.mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    @Volatile private var recent: Triple<String, Long, Document>? = null
    /** Details and episodes are on one page, which is opened once for both. */
    private suspend fun work(url: String): Document = recent?.takeIf { it.first == url && System.currentTimeMillis() - it.second < 15_000 }?.third
        ?: fetchRendered(url, ".content-details, .content-languages, .content-episodes", ".episode-list a").also { recent = Triple(url, System.currentTimeMillis(), it) }

    override suspend fun clearTransientCache() { super<HttpMangaSource>.clearTransientCache(); recent = null }

    override suspend fun getServers(episodeUrlOrId: String): List<VideoServer> = listOf(VideoServer("onsen", name, "1080p", 1080, version = VideoVersion.SUB, opensInBrowser = true))

    override suspend fun openServer(episodeUrlOrId: String, server: VideoServer): VideoAccess =
        VideoAccess.Page(if (episodeUrlOrId.startsWith("http")) episodeUrlOrId else "$baseUrl/watch/${episodeUrlOrId.substringBeforeLast('/')}?episode=${episodeUrlOrId.substringAfterLast('/')}")

    private companion object {
        const val SIZE = 30
        const val LIST = ".content-index"
        const val CARD = ".content-index .content"
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(AnimeOnsenSource(client))
}

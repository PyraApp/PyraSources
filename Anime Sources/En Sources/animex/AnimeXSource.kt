package com.pyramanga.sources.animex

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup

/**
 * The catalogue, the episodes and the servers come from the open lists the site's own pages read. Its video server
 * answers nobody but the site's player, so an episode always plays in that player, in the browser engine.
 */
class AnimeXSource(client: OkHttpClient) : HttpMangaSource(client), AnimeSource {
    override val id = "animex"
    override val name = "AnimeX"
    override val baseUrl = "https://animex.one"
    override val type = SourceType.API
    override val lang = listOf("en")
    override val capabilities = SourceCapabilities(
        listOf(MangaSortOrder.LATEST, MangaSortOrder.POPULAR, MangaSortOrder.NEWEST),
        supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL,
        genreFilterOrders = listOf(MangaSortOrder.POPULAR, MangaSortOrder.NEWEST))

    override suspend fun getGenres(): List<SourceGenre> = GENRES.map { SourceGenre(it, it) }

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        if (sortOrder == MangaSortOrder.LATEST && genreId == null) {
            val answer = objectOf(fetchText("$LISTS/api/recent?page=$page", JSON))
            val rows = answer.arr("results").filterIsInstance<JsonObject>()
            if (rows.isEmpty() && page == 1) throw structureChanged("The list of new episodes is empty")
            return Paginated(rows.mapNotNull(::work).distinctBy { it.id }, page, answer.flag("hasNextPage"))
        }
        return catalogue(page, if (sortOrder == MangaSortOrder.NEWEST) "CREATED_AT" else "POPULARITY", buildJsonObject { genreId?.let { put("genres", buildJsonArray { add(it) }) } })
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> =
        if (query.isBlank()) Paginated(emptyList(), page, false) else catalogue(page, "POPULARITY", buildJsonObject { put("query", query.trim()) })

    private suspend fun catalogue(page: Int, order: String, filter: JsonObject): Paginated<Manga> {
        val ask = buildJsonObject {
            put("query", QUERY)
            put("variables", buildJsonObject {
                put("filter", filter); put("limit", SIZE); put("offset", (page - 1) * SIZE)
                put("sort", buildJsonArray { add(buildJsonObject { put("field", order); put("direction", "DESC") }) })
            })
        }
        val found = objectOf(ask("$LISTS/graphql", ask.toString())).obj("data")?.obj("catalogAnime") ?: throw structureChanged("The catalogue gave no list")
        return Paginated(found.arr("items").filterIsInstance<JsonObject>().mapNotNull(::work).distinctBy { it.id }, page, found.flag("hasNextPage"))
    }

    private suspend fun ask(url: String, body: String): String {
        val request = Request.Builder().url(url).tag(String::class.java, id).header("Referer", "$baseUrl/").header("Accept", "application/json").post(body.toRequestBody("application/json".toMediaType())).build()
        val response = try { httpClient.newCall(request).await() } catch (failure: java.io.IOException) { throw SourceException(SourceErrorKind.NETWORK, id, failure.message.orEmpty(), cause = failure) }
        return response.use { if (!it.isSuccessful) throw SourceException(SourceErrorKind.HTTP, id, "HTTP ${it.code} ($url)", httpCode = it.code); it.body.string() }
    }

    private fun objectOf(text: String) = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: throw structureChanged("The list is not readable")
    private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull == true
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()

    private fun work(row: JsonObject): Manga? {
        val key = row.text("anilistId").ifBlank { return null }
        val title = row.text("titleEnglish").ifBlank { row.text("titleRomaji") }.ifBlank { return null }
        val cover = row.obj("coverImage")
        return Manga(key, id, title, cover?.text("extraLarge")?.ifBlank { null } ?: cover?.text("large").orEmpty(), workUrl(key, title),
            genres = row.arr("genres").filterIsInstance<JsonPrimitive>().map { it.content }, status = status(row.text("status")),
            rating = (row.text("averageScore").ifBlank { row.text("meanScore") }).toFloatOrNull()?.div(10)?.takeIf { it > 0 },
            isAdult = row.flag("isAdult"), lastUpdated = row.text("airingAt").toLongOrNull()?.times(1000) ?: 0,
            alternativeTitles = listOfNotNull(row.text("titleRomaji").takeIf { it.isNotBlank() && it != title }), type = "anime", contentLanguage = "en", originalLanguage = "ja")
    }

    private fun status(value: String) = when (value) { "FINISHED" -> MangaStatus.COMPLETED; "RELEASING" -> MangaStatus.ONGOING; "HIATUS" -> MangaStatus.HIATUS; "CANCELLED" -> MangaStatus.CANCELLED; else -> MangaStatus.UNKNOWN }

    /** The number at the end of an address is the title. The words before it are only for people. */
    private fun workUrl(key: String, title: String = "") = "$baseUrl/anime/" + title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "anime" } + "-$key"
    override fun workIdOf(url: String): String? = Regex("/anime/[^/?#]*?-?(\\d+)(?:[/?#]|$)").find(url)?.groupValues?.get(1) ?: Regex("/watch/[^/?#]*?-?(\\d+)-episode-[\\d.]+").find(url)?.groupValues?.get(1)
    private fun address(value: String) = if (value.startsWith("http")) value else workUrl(value)

    /** The title page carries its data as a script object. Only the plain values are read from it. */
    internal class Facts(page: String) {
        private val data = page.substringAfter("animeInfo:", "")
        val found = data.isNotEmpty()
        fun text(key: String, from: String = data) = Regex("(?<![\\w\"])$key:\"((?:[^\"\\\\]|\\\\.)*)\"").find(from)?.groupValues?.get(1)?.let { runCatching { Json.parseToJsonElement("\"$it\"").jsonPrimitive.content }.getOrNull() }.orEmpty()
        fun number(key: String) = Regex("(?<![\\w\"])$key:(\\d+(?:\\.\\d+)?)").find(data)?.groupValues?.get(1)
        val genres = Regex("(?<!\\w)name:\"([^\"]+)\"").findAll(data.substringAfter("genres:[", "").substringBefore(']')).map { it.groupValues[1] }.toList()
        val key = Regex("(?<!\\w)slug:\"([^\"]+)\",idMal:").find(data)?.groupValues?.get(1)
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val url = address(mangaUrlOrId)
        val facts = Facts(fetchDocumentReusingRecent(url).html())
        val title = facts.text("titleEnglish").ifBlank { facts.text("titleRomaji") }
        if (!facts.found || title.isBlank()) throw structureChanged("The title page has no data")
        val key = facts.number("anilistId") ?: workIdOf(url) ?: throw structureChanged("The title has no number")
        return Manga(key, id, title, facts.text("extraLarge").ifBlank { facts.text("large") }, workUrl(key, title),
            description = Jsoup.parse(facts.text("description").replace("\n", " ").replace(Regex("(?i)<br\\s*/?>"), "\n")).wholeText().replace(Regex("\n\\s*\n\\s*"), "\n\n").trim(),
            genres = facts.genres, status = status(facts.text("status")), rating = facts.number("averageScore")?.toFloatOrNull()?.div(10)?.takeIf { it > 0 },
            alternativeTitles = listOfNotNull(facts.text("titleRomaji").takeIf { it.isNotBlank() && it != title }, facts.text("ja").takeIf(String::isNotBlank)).distinct(),
            type = "anime", contentLanguage = "en", originalLanguage = "ja")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val url = address(mangaUrlOrId)
        val facts = Facts(fetchDocumentReusingRecent(url).html())
        val title = facts.key ?: throw structureChanged("The title page names no episode list")
        val work = workIdOf(url) ?: facts.number("anilistId") ?: return emptyList()
        val rows = (runCatching { Json.parseToJsonElement(fetchText("$EPISODES/episodes?id=${encodeQueryParam(title)}", JSON)) as? JsonArray }.getOrElse { throw if (it is SourceException) it else structureChanged("The episode list is not readable") } ?: return emptyList())
        return rows.filterIsInstance<JsonObject>().filter { it.flag("hasSub") || it.flag("hasDub") || it["hasSub"] == null }.mapNotNull { row ->
            val number = row.text("number").ifBlank { return@mapNotNull null }
            val called = row.obj("titles")?.text("en").orEmpty().ifBlank { "Episode $number" }
            Chapter("$title/$number", work, id, if (called == "Episode $number") called else "Episode $number: $called", number.toFloatOrNull() ?: 0f, "$PLAYER/e/$title/$number",
                dateUpload = parseIsoInstant(row.text("airDateUtc")), language = "en")
        }.sortedByDescending { it.number }.mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getServers(episodeUrlOrId: String): List<VideoServer> {
        val (title, number) = episode(episodeUrlOrId)
        val answer = objectOf(fetchText("$EPISODES/servers?id=${encodeQueryParam(title)}&epNum=${encodeQueryParam(number)}", JSON))
        return listOf("subProviders" to VideoVersion.SUB, "dubProviders" to VideoVersion.DUB).filter { (list, _) -> answer.arr(list).isNotEmpty() }.map { (list, version) ->
            // The player picks among its own servers and changes quality with the connection.
            val note = answer.arr(list).filterIsInstance<JsonObject>().joinToString(" · ") { it.text("id") }
            VideoServer(version.name.lowercase(), note.ifBlank { name }, "Auto", version = version, opensInBrowser = true)
        }.ifEmpty { throw SourceException(SourceErrorKind.NOT_FOUND, id, "This episode has no server yet") }
    }

    override suspend fun openServer(episodeUrlOrId: String, server: VideoServer): VideoAccess {
        val (title, number) = episode(episodeUrlOrId)
        return VideoAccess.Page("$PLAYER/e/$title/$number?lang=${server.id}&autoplay=1")
    }

    private fun episode(value: String): Pair<String, String> = value.removePrefix("$PLAYER/e/").trim('/').let { it.substringBeforeLast('/') to it.substringAfterLast('/') }

    private companion object {
        const val LISTS = "https://graphql.animex.one"
        const val EPISODES = "https://pp.animex.one/rest/api"
        const val PLAYER = "https://plyr.animex.one"
        const val SIZE = 30
        val JSON = mapOf("Accept" to "application/json")
        const val QUERY = "query Catalog(\$filter: AnimeCatalogFilterInput, \$sort: [AnimeSortInput!], \$limit: Int, \$offset: Int) { catalogAnime(filter: \$filter, sort: \$sort, limit: \$limit, offset: \$offset) { items { anilistId titleRomaji titleEnglish coverImage status averageScore genres } hasNextPage } }"
        val GENRES = listOf("Action", "Adventure", "Comedy", "Drama", "Ecchi", "Fantasy", "Horror", "Mahou Shoujo", "Mecha", "Music", "Mystery", "Psychological", "Romance", "Sci-Fi", "Slice of Life", "Sports", "Supernatural", "Thriller")
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(AnimeXSource(client))
}

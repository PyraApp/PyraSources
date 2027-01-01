package com.pyramanga.sources.internet_archive

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import java.net.URLEncoder

/** Open films and classic cartoons that the Internet Archive offers for free viewing. */
class InternetArchiveSource(client: OkHttpClient) : HttpMangaSource(client), AnimeSource {
    override val id = "internet-archive"
    override val name = "Internet Archive"
    override val baseUrl = "https://archive.org"
    override val type = SourceType.API
    override val lang = listOf("en")
    override val capabilities = SourceCapabilities(listOf(MangaSortOrder.POPULAR, MangaSortOrder.NEWEST, MangaSortOrder.ALPHABETICAL),
        supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL)
    private val collections = linkedMapOf("more_animation" to "Open animation", "classic_cartoons" to "Classic cartoons", "vintage_cartoons" to "Vintage cartoons")

    override fun defaultHeaders() = mapOf("Referer" to "$baseUrl/", "Accept" to "application/json")
    override fun imageRequestHeaders(pageUrl: String) = mapOf("Referer" to "$baseUrl/")
    override suspend fun getGenres() = collections.map { (id, name) -> SourceGenre(id, name) }
    private fun key(value: String) = value.substringAfter("/details/").substringBefore('?').substringBefore('#').trim('/')
    override fun workIdOf(url: String) = key(url)
    private fun JsonObject.text(field: String): String = when (val value: JsonElement? = this[field]) {
        is JsonPrimitive -> value.content
        is JsonArray -> value.filterIsInstance<JsonPrimitive>().joinToString(", ") { it.content }
        else -> ""
    }

    private suspend fun query(page: Int, filter: String, order: String): Paginated<Manga> {
        val body = fetchText("/advancedsearch.php?q=${encodeQueryParam("mediatype:movies AND $filter")}&fl[]=identifier&fl[]=title&fl[]=creator&fl[]=publicdate&sort[]=${encodeQueryParam(order)}&rows=24&page=$page&output=json")
        val answer = runCatching { (Json.parseToJsonElement(body) as? JsonObject)?.obj("response") }.getOrNull() ?: throw structureChanged("The Archive search did not return JSON")
        val works = answer.arr("docs").filterIsInstance<JsonObject>().map { row ->
            val key = row.str("identifier")
            Manga(key, id, row.text("title"), "$baseUrl/services/img/$key", "$baseUrl/details/$key", author = row.text("creator"), type = "anime", contentLanguage = "en")
        }
        return Paginated(works, page, page * 24 < (answer.int("numFound") ?: 0))
    }

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> =
        query(page, "collection:(${genreId?.takeIf(collections::containsKey) ?: collections.keys.joinToString(" OR ")})", when (sortOrder) {
            MangaSortOrder.NEWEST -> "publicdate desc"; MangaSortOrder.ALPHABETICAL -> "titleSorter asc"; else -> "downloads desc" })
    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> = if (query.isBlank()) Paginated(emptyList(), page, false)
        else query(page, "collection:animationandcartoons AND title:(${query.replace(Regex("[^\\p{L}\\p{N} ]"), " ").trim()})", "downloads desc")

    private suspend fun metadata(key: String): JsonObject {
        val body = fetchText("/metadata/$key")
        val answer = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: throw structureChanged("The Archive record is not JSON")
        if (answer.obj("metadata") == null) throw SourceException(SourceErrorKind.NOT_FOUND, id, "The Archive no longer lists this item")
        return answer
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val key = key(mangaUrlOrId)
        val record = metadata(key).obj("metadata")!!
        return Manga(key, id, record.text("title"), "$baseUrl/services/img/$key", "$baseUrl/details/$key", author = record.text("creator"),
            description = Jsoup.parse(record.text("description")).text(), genres = record.text("subject").split(';', ',').map(String::trim).filter { it.length in 2..30 }.distinct().take(12),
            status = MangaStatus.COMPLETED, type = "anime", contentLanguage = "en", lastUpdated = PublishedDate.parse(record.text("publicdate")))
    }

    private class Rendition(val name: String, val original: String, val height: Int?, val format: String, val size: Long)
    private fun renditions(record: JsonObject) = record.arr("files").filterIsInstance<JsonObject>().mapNotNull { file ->
        val name = file.str("name")
        if (name.substringAfterLast('.').lowercase() !in setOf("mp4", "m4v", "webm", "mkv", "ogv") || file.str("private") == "true") return@mapNotNull null
        Rendition(name, file.str("original").ifBlank { name }.substringBeforeLast('.'), file.int("height")?.takeIf { it > 0 }, file.str("format"), file.long("size") ?: 0)
    }
    private fun file(key: String, name: String) = "$baseUrl/download/$key/" + name.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val key = key(mangaUrlOrId)
        val record = metadata(key)
        val date = PublishedDate.parse(record.obj("metadata")!!.text("publicdate"))
        val titles = renditions(record).map { it.original }.distinct().sortedWith(compareBy({ parseChapterNumber(it) }, { it }))
        if (titles.isEmpty()) throw SourceException(SourceErrorKind.NOT_FOUND, id, "This item has no video file")
        return titles.mapIndexed { index, title ->
            Chapter("$key/$title", key, id, title.substringAfterLast('/').replace('_', ' '), (index + 1).toFloat(), "$baseUrl/details/$key/${URLEncoder.encode(title, "UTF-8")}", dateUpload = date, language = "en")
        }.asReversed().mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    /** The item's key and the episode's file title. */
    private fun episode(urlOrId: String): Pair<String, String> {
        val address = urlOrId.substringAfter("/details/")
        val title = address.substringAfter('/')
        return address.substringBefore('/') to if ("/details/" in urlOrId) java.net.URLDecoder.decode(title, "UTF-8") else title
    }

    override suspend fun getServers(episodeUrlOrId: String): List<VideoServer> {
        val (key, title) = episode(episodeUrlOrId)
        return renditions(metadata(key)).filter { it.original == title }
            .sortedWith(compareByDescending<Rendition> { it.height ?: 0 }.thenByDescending { it.size })
            .map { VideoServer(it.name, name, it.height?.let { height -> "${height}p" } ?: it.format, it.height, it.size.takeIf { size -> size > 0 }) }
            .ifEmpty { throw SourceException(SourceErrorKind.NOT_FOUND, id, "This episode has no playable file") }
    }

    override suspend fun openServer(episodeUrlOrId: String, server: VideoServer): VideoAccess {
        val (key, title) = episode(episodeUrlOrId)
        val subtitles = metadata(key).arr("files").filterIsInstance<JsonObject>().map { it.str("name") }
            .filter { it.substringAfterLast('.').lowercase() in setOf("srt", "vtt", "ass") && it.startsWith(title) }
            .map { SubtitleTrack(file(key, it), Regex("[._-]([a-z]{2,3})(?:-[A-Za-z0-9]{2,4})?(?:\\.asr)?\\.\\w+$").find(it)?.groupValues?.get(1) ?: "und", it.substringAfterLast('/')) }
        return VideoAccess.Stream(VideoStream(file(key, server.id), server.quality, server.height, mapOf("Referer" to "$baseUrl/"), subtitles))
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(InternetArchiveSource(client))
}

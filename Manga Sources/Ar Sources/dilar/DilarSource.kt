package com.pyramanga.sources.dilar

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.ChapterContent
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.model.MangaStatus
import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.model.Paginated
import com.pyramanga.app.domain.model.SourceType
import com.pyramanga.app.domain.source.PageAccess
import com.pyramanga.app.domain.source.RenderedChapterRequest
import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceCapabilities
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.utils.CloudflareChallengeException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class DilarSource(client: OkHttpClient) : HttpMangaSource(client), RenderedChapterSource {
    override val id = "dilar"
    override val name = "Dilar"
    override val baseUrl = "https://dilar.tube"
    override val lang = listOf("ar")
    override val type = SourceType.BOTH
    override val capabilities = SourceCapabilities(listOf(MangaSortOrder.LATEST, MangaSortOrder.POPULAR), true, false,
        PageAccess.FULL, hasLockedChapters = true)

    private val base = baseUrl.toHttpUrl()
    private val apiHeaders = mapOf("Accept" to "application/json", "X-Requested-With" to "XMLHttpRequest")

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(page > 0 && sortOrder in capabilities.sortOrders && genreId == null)
        return if (sortOrder == MangaSortOrder.POPULAR) {
            if (page != 1) return Paginated(emptyList(), page, false)
            val data = get("/api/rankings")
            Paginated(works(data, "topSeries"), page, false)
        } else {
            val data = get("/api/series?page=$page")
            Paginated(works(data, "series"), page, page < (data.int("totalPages") ?: page))
        }
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        require(page > 0)
        val payload = buildJsonObject {
            put("query", query.trim())
            put("page", page)
        }
        val request = Request.Builder().url("$baseUrl/api/search/filter").tag(String::class.java, id)
            .header("Origin", baseUrl).header("Referer", "$baseUrl/")
            .apply { apiHeaders.forEach { (key, value) -> header(key, value) } }
            .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        val response = try {
            httpClient.newCall(request).await()
        } catch (error: CloudflareChallengeException) {
            throw SourceException(SourceErrorKind.PROTECTION, id, error.challengeUrl, cause = error)
        } catch (error: IOException) {
            throw SourceException(SourceErrorKind.NETWORK, id, error.message.orEmpty(), cause = error)
        }
        val data = withContext(Dispatchers.IO) {
            response.use {
                if (!it.isSuccessful) throw SourceException(SourceErrorKind.HTTP, id, "HTTP ${it.code} (Dilar search)", it.code)
                parse(it.body.string())
            }
        }
        val pageSize = data.int("perPage") ?: return Paginated(works(data, "rows"), page, false)
        return Paginated(works(data, "rows"), page, (data.int("total") ?: 0) > page.toLong() * pageSize)
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga =
        manga(get("/api/series/${seriesId(mangaUrlOrId)}")) ?: throw structureChanged("Dilar work data is incomplete")

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val series = seriesId(mangaUrlOrId)
        val workPath = mangaUrlOrId.toHttpUrlOrNull()?.pathSegments?.getOrNull(2)
            ?: getMangaDetails(series).url.toHttpUrl().pathSegments[2]
        val document = get("/api/series/$series/chapters")
        if ("chapters" !in document) throw structureChanged("Dilar chapter list is missing")
        val now = System.currentTimeMillis()
        return document.arr("chapters").filterIsInstance<JsonObject>().flatMap { chapter ->
            val number = chapter.str("chapter").removeSuffix(".00")
            chapter.arr("releases").filterIsInstance<JsonObject>().mapNotNull { release ->
                val releaseId = release.str("id").takeIf { it.matches(NUMERIC_ID) } ?: return@mapNotNull null
                if (number.isBlank()) return@mapNotNull null
                val url = base.newBuilder().addPathSegment("reader").addPathSegment(series).addPathSegment(workPath)
                    .addPathSegment(number).addQueryParameter("release", releaseId).build().toString()
                val alwaysLocked = chapter.flag("lock") || release.flag("lock")
                val appOnly = listOf(chapter, release).filter { it.flag("app_only") }
                val deadlines = appOnly.map { parseIsoInstant(it.str("app_only_until")) }
                val unlock = deadlines.maxOrNull()?.takeIf { !alwaysLocked && deadlines.all { it > 0L } }
                val locked = alwaysLocked || (appOnly.isNotEmpty() && (unlock == null || unlock > now))
                val title = listOf(number, chapter.str("title")).filter(String::isNotBlank).joinToString(" — ")
                Chapter(releaseId, series, id, title, number.toFloatOrNull()?.takeIf(Float::isFinite) ?: -1f, url,
                    dateUpload = parseIsoInstant(release.str("created_at")),
                    scanlator = release.obj("initialTeam")?.str("name").orEmpty(), isLocked = locked,
                    language = "ar", unlockAtMillis = unlock.takeIf { locked })
            }
        }.distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = readerUrl(chapterUrlOrId)?.toString() ?: throw structureChanged("Dilar chapter requires its reader URL")
        val document = fetchDocument(url)
        val slots = document.select(READER_SLOT_SELECTOR)
        val images = document.select(READER_IMAGE_SELECTOR).map { it.sourceImage() }
        if (slots.isNotEmpty()) {
            val headers = imageRequestHeaders(url)
            val seen = hashSetOf<String>()
            val pages = slots.mapIndexedNotNull { index, slot ->
                val image = slot.select(READER_IMAGE_SELECTOR).singleOrNull()?.sourceImage()
                    ?.takeIf { it.toHttpUrlOrNull()?.isHttps == true && seen.add(it) }
                image?.let { Page(index, url, it, headers) }
            }
            return ChapterContent(pages, withheldPageCount = slots.size - pages.size, webUrl = url)
        }
        if (images.isEmpty() || images.any { it.toHttpUrlOrNull()?.isHttps != true } || images.distinct().size != images.size)
            throw structureChanged("Dilar pages are rendered by its public reader")
        return ChapterContent(images.mapIndexed { index, image -> Page(index, url, image, imageRequestHeaders(url)) }, webUrl = url)
    }

    override fun renderedChapterRequest(chapterUrl: String): RenderedChapterRequest? =
        readerUrl(chapterUrl)?.let { RenderedChapterRequest(it.toString(), READER_SLOT_SELECTOR) }

    override fun imageRequestHeaders(pageUrl: String): Map<String, String> =
        mapOf("Referer" to (readerUrl(pageUrl)?.toString() ?: "$baseUrl/"))

    private suspend fun get(endpoint: String) = parse(fetchText(endpoint, apiHeaders))

    private fun parse(body: String): JsonObject =
        runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw structureChanged("Dilar did not return series data")

    private fun works(json: JsonObject, field: String): List<Manga> {
        if (field !in json) throw structureChanged("Dilar catalogue field is missing")
        return json.arr(field).filterIsInstance<JsonObject>().mapNotNull(::manga)
    }

    private fun manga(item: JsonObject): Manga? {
        val key = item.str("id").takeIf { it.matches(NUMERIC_ID) } ?: return null
        val title = item.str("title").takeIf(String::isNotBlank) ?: return null
        if (item.str("series_type_id") == "99" || item.obj("seriesType")?.str("title") == "رواية") return null
        val alternate = item.obj("synonyms")?.values.orEmpty().flatMap { value ->
            (value as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        }.filter { it.isNotBlank() && it != title }.distinct()
        val url = base.newBuilder().addPathSegment("series").addPathSegment(key).addPathSegment(title).build().toString()
        val cover = item.str("cover").substringBeforeLast('.').takeIf(String::isNotBlank)?.let {
            base.newBuilder().addPathSegments("uploads/manga/cover").addPathSegment(key).addPathSegment("large_$it.webp").build().toString()
        }.orEmpty()
        val staff = item.arr("staff").filterIsInstance<JsonObject>()
        return Manga(key, id, title, cover, url,
            author = staff.filter { it.obj("Staff")?.str("role") == "Author" }.joinToString { it.str("name") },
            artist = staff.filter { it.obj("Staff")?.str("role") == "Artist" }.joinToString { it.str("name") },
            description = item.str("summary"), genres = item.arr("categories").filterIsInstance<JsonObject>().map { it.str("name") },
            status = when (item.str("translation_status")) {
                "ongoing" -> MangaStatus.ONGOING
                "completed" -> MangaStatus.COMPLETED
                "hiatus" -> MangaStatus.HIATUS
                "dropped" -> MangaStatus.CANCELLED
                else -> MangaStatus.UNKNOWN
            },
            isAdult = item.flag("over17"), alternativeTitles = alternate,
            lastUpdated = parseIsoInstant(item.str("updated_at")), contentLanguage = "ar")
    }

    private fun seriesId(raw: String): String {
        val url = raw.toHttpUrlOrNull()
        val key = if (url == null) raw else if (url.isHttps && url.host == base.host && url.pathSegments.firstOrNull() == "series")
            url.pathSegments.getOrNull(1).orEmpty() else ""
        return key.takeIf { it.matches(NUMERIC_ID) } ?: throw structureChanged("Invalid Dilar work identity")
    }

    private fun readerUrl(raw: String): HttpUrl? = raw.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.host == base.host && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
            it.pathSegments.size == 4 && it.pathSegments[0] == "reader" && it.pathSegments[1].matches(NUMERIC_ID) &&
            it.queryParameter("release")?.matches(NUMERIC_ID) == true
    }

    companion object {
        private val NUMERIC_ID = Regex("[0-9]{1,20}")
        private const val READER_SLOT_SELECTOR = ".mpg-filtered[data-page-index]"
        private const val READER_IMAGE_SELECTOR = "img[src*='/uploads/releases/']"
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(DilarSource(client))
}

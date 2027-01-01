package com.pyramanga.sources.mangadex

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
import com.pyramanga.app.domain.source.SourceCapabilities
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/** Each chapter-language edition owns independent source IDs and cache keys. */
class MangaDexSource(client: OkHttpClient, private val language: String) : HttpMangaSource(client) {
    override val id = "mangadex-$language"
    override val name = "MangaDex"
    override val baseUrl = "https://mangadex.org"
    override val lang = listOf(language)
    override val type = SourceType.API
    override val capabilities = SourceCapabilities(
        sortOrders = listOf(MangaSortOrder.LATEST, MangaSortOrder.POPULAR, MangaSortOrder.NEWEST),
        supportsSearch = true, supportsGenreFilter = false, pageAccess = PageAccess.FULL
    )
    override fun defaultHeaders() = mapOf("Accept" to "application/json", "User-Agent" to "Pyra/1.0.0 (Android)")
    private val api = "https://api.mangadex.org".toHttpUrl()
    private val imageBase = "https://uploads.mangadex.org".toHttpUrl()

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(sortOrder in capabilities.sortOrders && genreId == null)
        val field = when (sortOrder) {
            MangaSortOrder.LATEST -> "latestUploadedChapter"
            MangaSortOrder.POPULAR -> "followedCount"
            else -> "createdAt"
        }
        return catalogue(page, null, field)
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> =
        catalogue(page, query, if (query.isBlank()) "latestUploadedChapter" else "relevance")

    private suspend fun catalogue(page: Int, query: String?, order: String): Paginated<Manga> {
        require(page > 0)
        val offset = (page.toLong() - 1) * MANGA_PAGE_SIZE
        if (offset >= MAX_LIST_OFFSET) return Paginated(emptyList(), page, false)
        val result = get("manga") {
            addQueryParameter("availableTranslatedLanguage[]", language)
            addQueryParameter("includes[]", "cover_art")
            addQueryParameter("order[$order]", "desc")
            addQueryParameter("limit", MANGA_PAGE_SIZE.toString())
            addQueryParameter("offset", offset.toString())
            query?.takeIf(String::isNotBlank)?.let { addQueryParameter("title", it) }
        }
        val data = result.arr("data").filterIsInstance<JsonObject>()
        val items = data.mapNotNull { item -> parseManga(item, requireEdition = true) }
        return Paginated(items, page, data.isNotEmpty() && offset + data.size < minOf((result.int("total") ?: 0).toLong(), MAX_LIST_OFFSET))
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val key = entityId(mangaUrlOrId, "title")
        val item = get("manga/$key") {
            addQueryParameter("includes[]", "cover_art")
            addQueryParameter("includes[]", "author")
            addQueryParameter("includes[]", "artist")
        }.obj("data") ?: throw structureChanged("MangaDex work data is missing")
        return parseManga(item, requireEdition = true)
            ?: throw SourceException(SourceErrorKind.NOT_FOUND, id, "MangaDex has no $language chapters for this work")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val key = entityId(mangaUrlOrId, "title")
        val chapters = mutableListOf<Chapter>()
        var offset = 0
        while (offset <= MAX_LIST_OFFSET - CHAPTER_PAGE_SIZE) {
            val result = get("manga/$key/feed") {
                addQueryParameter("translatedLanguage[]", language)
                addQueryParameter("includes[]", "scanlation_group")
                addQueryParameter("includeExternalUrl", "0")
                addQueryParameter("order[volume]", "desc")
                addQueryParameter("order[chapter]", "desc")
                addQueryParameter("limit", CHAPTER_PAGE_SIZE.toString())
                addQueryParameter("offset", offset.toString())
            }
            val data = result.arr("data").filterIsInstance<JsonObject>()
            chapters += data.mapNotNull { item ->
                val attributes = item.obj("attributes") ?: return@mapNotNull null
                val chapterId = item.str("id").takeIf { it.matches(UUID) } ?: return@mapNotNull null
                if (attributes.str("translatedLanguage") != language || attributes.str("externalUrl").isNotBlank()) return@mapNotNull null
                val rawNumber = attributes.str("chapter")
                val title = attributes.str("title").takeIf(String::isNotBlank)
                val label = listOfNotNull(rawNumber.takeIf(String::isNotBlank), title).joinToString(" — ")
                if (label.isBlank()) return@mapNotNull null
                Chapter(chapterId, key, id, label, rawNumber.toFloatOrNull()?.takeIf(Float::isFinite) ?: -1f,
                    "$baseUrl/chapter/$chapterId", dateUpload = parseIsoInstant(attributes.str("publishAt")),
                    scanlator = relationNames(item, "scanlation_group"), language = language)
            }
            offset += data.size
            if (data.isEmpty() || offset >= (result.int("total") ?: offset)) break
        }
        return chapters.distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val key = entityId(chapterUrlOrId, "chapter")
        val release = get("chapter/$key").obj("data")?.obj("attributes") ?: throw structureChanged("MangaDex release is missing")
        if (release.str("translatedLanguage") != language || release.str("externalUrl").isNotBlank())
            throw SourceException(SourceErrorKind.NOT_FOUND, id, "The chapter does not belong to the $language edition")
        val endpoint = get("at-home/server/$key")
        val base = endpoint.str("baseUrl").toHttpUrlOrNull()?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
            ?: throw structureChanged("MangaDex image service is missing")
        val chapter = endpoint.obj("chapter") ?: throw structureChanged("MangaDex page list is missing")
        val hash = chapter.str("hash").takeIf { it.matches(IMAGE_HASH) } ?: throw structureChanged("MangaDex image list identity is missing")
        val urls = chapter.arr("data")
        if (urls.isEmpty()) throw structureChanged("MangaDex did not return page images")
        val webUrl = "$baseUrl/chapter/$key"
        val pages = urls.mapIndexedNotNull { index, entry ->
            val filename = (entry as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
                ?: return@mapIndexedNotNull null
            val url = base.newBuilder().addPathSegment("data").addPathSegment(hash).addPathSegment(filename).build().toString()
            Page(index, webUrl, url)
        }
        return ChapterContent(pages, urls.size - pages.size, webUrl)
    }

    private fun parseManga(item: JsonObject, requireEdition: Boolean): Manga? {
        val key = item.str("id").takeIf { it.matches(UUID) } ?: return null
        val attributes = item.obj("attributes") ?: return null
        val editions = attributes.arr("availableTranslatedLanguages").mapNotNull { (it as? JsonPrimitive)?.content }
        if (requireEdition && language !in editions) return null
        val titles = attributes.obj("title") ?: return null
        val localized = attributes.arr("altTitles").filterIsInstance<JsonObject>()
        val title = firstText(titles.str(language), localized.firstNotNullOfOrNull { it.str(language).takeIf(String::isNotBlank) },
            titles.str("en"), titles.values.firstNotNullOfOrNull { (it as? JsonPrimitive)?.content })
        if (title.isBlank()) return null
        val coverFile = item.arr("relationships").filterIsInstance<JsonObject>().firstOrNull { it.str("type") == "cover_art" }
            ?.obj("attributes")?.str("fileName").orEmpty()
        val cover = coverFile.takeIf(String::isNotBlank)?.let {
            imageBase.newBuilder().addPathSegment("covers").addPathSegment(key).addPathSegment("$it.512.jpg").build().toString()
        }.orEmpty()
        val descriptions = attributes.obj("description")
        return Manga(key, id, title, cover, "$baseUrl/title/$key", author = relationNames(item, "author"),
            artist = relationNames(item, "artist"), description = firstText(descriptions?.str(language), descriptions?.str("en")),
            genres = attributes.arr("tags").filterIsInstance<JsonObject>().mapNotNull { tag ->
                val names = tag.obj("attributes")?.obj("name") ?: return@mapNotNull null
                firstText(names.str(language), names.str("en")).takeIf(String::isNotBlank)
            }, status = when (attributes.str("status")) {
                "ongoing" -> MangaStatus.ONGOING
                "completed" -> MangaStatus.COMPLETED
                "hiatus" -> MangaStatus.HIATUS
                "cancelled" -> MangaStatus.CANCELLED
                else -> MangaStatus.UNKNOWN
            }, isAdult = attributes.str("contentRating") in setOf("erotica", "pornographic"),
            lastUpdated = parseIsoInstant(attributes.str("updatedAt")), contentLanguage = language,
            originalLanguage = attributes.str("originalLanguage"))
    }

    private fun relationNames(item: JsonObject, type: String): String =
        item.arr("relationships").filterIsInstance<JsonObject>().filter { it.str("type") == type }
            .mapNotNull { it.obj("attributes")?.str("name")?.takeIf(String::isNotBlank) }.joinToString()

    private suspend fun get(path: String, query: HttpUrl.Builder.() -> Unit = {}): JsonObject {
        val url = api.newBuilder().addPathSegments(path).apply(query).build()
        val body = fetchText(url.toString().replace("[", "%5B").replace("]", "%5D"), mapOf("Accept" to "application/json"))
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw structureChanged("MangaDex did not return API data")
        if (root.str("result") != "ok") throw structureChanged("MangaDex rejected the request")
        return root
    }

    private fun entityId(raw: String, path: String): String {
        val url = raw.toHttpUrlOrNull()
        val key = if (url == null) raw else if (url.isHttps && url.host in setOf("mangadex.org", "www.mangadex.org") &&
            url.pathSegments.firstOrNull() == path) url.pathSegments.getOrNull(1).orEmpty() else ""
        return key.takeIf { it.matches(UUID) } ?: throw structureChanged("Invalid MangaDex identity")
    }

    companion object {
        private const val MANGA_PAGE_SIZE = 32
        private const val CHAPTER_PAGE_SIZE = 100
        private const val MAX_LIST_OFFSET = 10_000L
        private val UUID = Regex("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
        private val IMAGE_HASH = Regex("[a-fA-F0-9]{16,128}")
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf("ar", "en", "es").map { MangaDexSource(client, it) }
}

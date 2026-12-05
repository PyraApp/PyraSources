package com.pyramanga.app.data.remote.sources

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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

class ProComicSource(client: OkHttpClient) : HttpMangaSource(client) {
    override val id = "procomic"
    override val name = "ProComic"
    override val baseUrl = "https://procomic.pro"
    override val type = SourceType.HTML
    override val lang = listOf("ar")
    override val capabilities = SourceCapabilities(
        listOf(MangaSortOrder.LATEST), true, false, PageAccess.PREVIEW_ONLY, hasLockedChapters = true
    )

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> =
        catalogue(page, "")

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> = catalogue(page, query)

    private suspend fun catalogue(page: Int, search: String): Paginated<Manga> {
        require(page > 0)
        val response = api("/api/public/series/search") {
            addQueryParameter("status", "approved")
            addQueryParameter("sort", "latest")
            addQueryParameter("limit", "18")
            addQueryParameter("page", page.toString())
            if (search.isNotBlank()) addQueryParameter("search", search.trim())
        }
        val works = response.rows("data").mapNotNull { item ->
            val key = item.str("id").takeIf(ID::matches) ?: return@mapNotNull null
            val slug = item.str("slug").takeIf(SLUG::matches) ?: return@mapNotNull null
            if (item.str("type") !in IMAGE_SERIES || item.flag("isBlockedSeries")) return@mapNotNull null
            manga(item, key, "$baseUrl/ar/$slug-$key")
        }
        val pages = response.obj("meta")?.int("pages") ?: throw structureChanged("Missing ProComic catalogue pagination")
        return Paginated(works.distinctBy(Manga::id), page, page < pages)
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val (key, url) = workAddress(mangaUrlOrId)
        val document = fetchDocumentReusingRecent(url)
        val info = document.publicProps { it.obj("series")?.str("id") == key }?.obj("series")
            ?: throw structureChanged("Missing ProComic series record")
        return manga(info, key, url)?.copy(
            coverUrl = document.selectFirst("main img[alt]")?.absUrl("src")?.let(::https).orEmpty().ifBlank { cover(info) }
        ) ?: throw structureChanged("Missing ProComic series title")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val (key, url) = workAddress(mangaUrlOrId)
        val series = getMangaDetails(url)
        require(series.type in IMAGE_SERIES)
        val slug = url.substringAfterLast('/').removeSuffix("-$key")
        val result = linkedMapOf<String, Chapter>()
        var offset = 0
        for (page in 1..200) {
            val response = api("/api/public/${series.type}/$key/chapters") {
                addQueryParameter("page", page.toString())
                addQueryParameter("limit", "30")
                addQueryParameter("order", "desc")
            }
            val rows = response.rows("data")
            val total = response.int("total") ?: throw structureChanged("Missing ProComic chapter count")
            for (item in rows) {
                val release = item.str("id").takeIf(ID::matches) ?: continue
                val number = item.str("chapter_number").takeIf(CHAPTER_NUMBER::matches) ?: continue
                if (item.str("content_id") != key || !item.str("language").equals("ar", ignoreCase = true)) continue
                val chapterUrl = "$baseUrl/ar/chapter/$slug-$number-$release"
                result.putIfAbsent(release, Chapter(
                    release, key, id, item.str("title").ifBlank { "الفصل $number" },
                    number.toFloatOrNull() ?: -1f, chapterUrl,
                    dateUpload = parseIsoInstant(item.str("published_at")),
                    scanlator = item.str("translator"), language = "ar",
                    isLocked = LOCK_FIELDS.any(item::flag), sourceOrder = result.size
                ))
            }
            offset += rows.size
            if (offset >= total) return result.values.toList()
            if (rows.isEmpty()) break
        }
        throw structureChanged("ProComic returned an incomplete chapter list")
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = address(chapterUrlOrId, chapter = true)
        val chapter = url.pathSegments.last().substringAfterLast('-')
        val document = fetchDocument(url.toString())
        val reader = document.publicProps { it.str("chapterId") == chapter && it["images"] is JsonArray }
        if (reader == null || reader.obj("protectionV2") != null || reader.obj("deferredMedia") != null) {
            // The public response supplies the series and chapter metadata even when the
            // reader requires interactions on the publisher's site to reveal the remaining pages.
            if (reader != null || document.publicProps { it.str("chapterId") == chapter && it.obj("options") != null } != null)
                throw SourceException(SourceErrorKind.LOCKED, id, url.toString())
            throw structureChanged("Missing public ProComic reader data")
        }
        val images = reader.arr("images").map { value ->
            val image = value as? JsonObject
            https(firstText(image?.str("desktop"), image?.str("mobile")))
        }
        if (images.isEmpty() || images.any(String::isBlank)) throw structureChanged("Missing ProComic page images")
        val webUrl = url.toString()
        return ChapterContent(images.mapIndexed { index, image -> Page(index, webUrl, image, imageRequestHeaders(webUrl)) },
            webUrl = webUrl)
    }

    private fun manga(item: JsonObject, key: String, url: String): Manga? {
        val title = item.str("title").takeIf(String::isNotBlank) ?: return null
        val metadata = item.obj("metadata")
        return Manga(key, id, title, cover(item), url, description = item.str("description"),
            author = metadata?.str("author").orEmpty(), artist = metadata?.str("artist").orEmpty(),
            status = when (item.str("progress")) {
                "مستمر" -> MangaStatus.ONGOING
                "مكتمل" -> MangaStatus.COMPLETED
                else -> MangaStatus.UNKNOWN
            },
            contentLanguage = "ar", type = item.str("type"))
    }

    private fun cover(item: JsonObject) =
        https(firstText(item.obj("coverImageApp")?.str("desktop"), item.str("coverImage"), item.str("thumbnail")))

    private fun workAddress(raw: String): Pair<String, String> {
        val url = address(raw, chapter = false)
        return url.pathSegments.last().substringAfterLast('-') to url.toString()
    }

    private fun address(raw: String, chapter: Boolean): HttpUrl {
        val url = raw.toHttpUrlOrNull()?.takeIf { it.isHttps && it.port == 443 && it.username.isEmpty() &&
            it.password.isEmpty() && it.host in SITE_HOSTS } ?: throw structureChanged("Invalid ProComic address")
        val prefix = if (chapter) listOf("ar", "chapter") else listOf("ar")
        val key = url.pathSegments.last()
        require(url.pathSegments.dropLast(1) == prefix && WORK_PATH.matches(key)) { "Invalid ProComic path" }
        return baseUrl.toHttpUrl().newBuilder().encodedPath(url.encodedPath).build()
    }

    private suspend fun api(path: String, params: HttpUrl.Builder.() -> Unit): JsonObject {
        val url = baseUrl.toHttpUrl().newBuilder().encodedPath(path).apply(params).build()
        val body = fetchText(url.toString(), mapOf("Accept" to "application/json"))
        return runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw structureChanged("Invalid ProComic catalogue response")
    }

    private fun JsonObject.rows(key: String): List<JsonObject> =
        (this[key] as? JsonArray)?.filterIsInstance<JsonObject>()
            ?: throw structureChanged("Missing ProComic $key list")

    // Next.js streams public component props in numbered JSON frames in the HTML response.
    private fun Document.publicProps(match: (JsonObject) -> Boolean): JsonObject? {
        val frames = select("script").asSequence().mapNotNull { script ->
            val frame = script.data().substringAfter("self.__next_f.push(", "").substringBeforeLast(")")
            if (frame.isBlank()) null else runCatching {
                val entry = Json.parseToJsonElement(frame) as? JsonArray
                (entry?.getOrNull(1) as? JsonPrimitive)?.content.takeIf { entry?.firstOrNull()?.toString() == "1" }
            }.getOrNull()
        }.joinToString("")
        return frames.lineSequence().firstNotNullOfOrNull { row ->
            val value = row.substringAfter(':', "")
            if (!value.startsWith('[') && !value.startsWith('{')) null
            else runCatching { Json.parseToJsonElement(value) }.getOrNull()?.let { findProps(it, match, 0) }
        }
    }

    private fun findProps(value: kotlinx.serialization.json.JsonElement, match: (JsonObject) -> Boolean,
                          depth: Int): JsonObject? {
        if (depth > 60) return null
        return when (value) {
            is JsonObject -> if (match(value)) value else value.values.firstNotNullOfOrNull { findProps(it, match, depth + 1) }
            is JsonArray -> value.firstNotNullOfOrNull { findProps(it, match, depth + 1) }
            else -> null
        }
    }

    private fun https(value: String): String = value.toHttpUrlOrNull()
        ?.takeIf { it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() }
        ?.toString().orEmpty()

    private companion object {
        val ID = Regex("[0-9]{1,15}")
        val SLUG = Regex("[a-z0-9][a-z0-9-]{0,240}")
        val WORK_PATH = Regex("[a-z0-9][a-z0-9.-]{0,267}-[0-9]{1,15}")
        val CHAPTER_NUMBER = Regex("[0-9]{1,8}(?:\\.[0-9]{1,5})?")
        val LOCK_FIELDS = listOf("lockedForever", "lockedByCoins", "lockedByShortlink", "lockedByExclusive")
        val IMAGE_SERIES = setOf("manga", "manhwa", "manhua")
        val SITE_HOSTS = setOf("procomic.pro", "www.procomic.pro", "procomic.net", "www.procomic.net")
    }
}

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
import com.pyramanga.app.domain.source.RenderedChapterRequest
import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceCapabilities
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

class ProComicSource(client: OkHttpClient, private val language: String = "ar") : HttpMangaSource(client), RenderedChapterSource {
    override val id = if (language == "ar") "procomic" else "procomic-$language"
    override val name = "ProComic"
    override val baseUrl = "https://procomic.pro"
    override val type = SourceType.HTML
    override val lang = listOf(language)
    override val capabilities = SourceCapabilities(
        listOf(MangaSortOrder.LATEST, MangaSortOrder.POPULAR, MangaSortOrder.NEWEST),
        true, false, PageAccess.PREVIEW_ONLY, hasLockedChapters = true
    )

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(page > 0 && sortOrder in capabilities.sortOrders && genreId == null)
        return when (sortOrder) {
            MangaSortOrder.LATEST -> latestUpdates(page)
            MangaSortOrder.POPULAR -> homepageShelf(page, "popular")
            MangaSortOrder.NEWEST -> homepageShelf(page, "initialRecentlyAdded")
            else -> error("Unsupported ProComic sorting: $sortOrder")
        }
    }

    private suspend fun homepageShelf(page: Int, key: String): Paginated<Manga> {
        // The site's home page publishes these shelves as complete, ordered lists.
        if (page > 1) return Paginated(emptyList(), page, false)
        val document = fetchDocumentReusingRecent("$baseUrl/$language")
        val shelf = document.publicProps { it[key] is JsonArray }
            ?: throw structureChanged("Missing ProComic $key shelf")
        return Paginated(translatedWorks(shelf.rows(key).mapNotNull(::catalogueWork)), page, false)
    }

    private suspend fun latestUpdates(page: Int): Paginated<Manga> {
        val response = api("/api/public/content/latest-updates") {
            addQueryParameter("limit", CATALOGUE_SIZE)
            addQueryParameter("category", "all")
            addQueryParameter("page", page.toString())
        }
        val works = response.rows("data").mapNotNull { item ->
            val key = item.str("mangaId").takeIf(ID::matches) ?: return@mapNotNull null
            val slug = item.str("mangaSlug").takeIf(SLUG::matches) ?: return@mapNotNull null
            val title = item.str("mangaTitle").takeIf(String::isNotBlank) ?: return@mapNotNull null
            if (!isImageSeries(item)) return@mapNotNull null
            val latest = item.rows("chapters").filter(::matchesLanguage)
                .maxOfOrNull { parseIsoInstant(it.str("publishedAt")) } ?: return@mapNotNull null
            Manga(key, id, title, cover(item), workUrl(slug, key), lastUpdated = latest,
                contentLanguage = language, type = item.str("type"))
        }.distinctBy(Manga::id).sortedByDescending(Manga::lastUpdated)
        val hasMore = response.obj("meta")?.let { it["hasMore"] as? JsonPrimitive }
            ?: throw structureChanged("Missing ProComic latest updates pagination")
        return Paginated(works, page, hasMore.content == "true")
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> {
        if (query.isBlank()) return browseManga(page, MangaSortOrder.LATEST, null)
        require(page > 0)
        val response = api("/api/public/series/search") {
            addQueryParameter("status", "approved")
            addQueryParameter("sort", "latest")
            addQueryParameter("limit", CATALOGUE_SIZE)
            addQueryParameter("page", page.toString())
            addQueryParameter("search", query.trim())
        }
        val pages = response.obj("meta")?.int("pages") ?: throw structureChanged("Missing ProComic catalogue pagination")
        return Paginated(translatedWorks(response.rows("data").mapNotNull(::catalogueWork)), page, page < pages)
    }

    private fun catalogueWork(item: JsonObject): Manga? {
        if (!isImageSeries(item)) return null
        val key = item.str("id").takeIf(ID::matches) ?: return null
        val slug = item.str("slug").takeIf(SLUG::matches) ?: return null
        return manga(item, key, workUrl(slug, key))
    }

    private suspend fun translatedWorks(works: List<Manga>): List<Manga> = coroutineScope {
        works.distinctBy(Manga::id).chunked(4).flatMap { batch ->
            batch.map { work ->
                async {
                    try {
                        work.takeIf { chapterRows(work.id, work.type).firstOrNull(::matchesLanguage) != null }
                    } catch (failure: SourceException) {
                        if (failure.kind != SourceErrorKind.NOT_FOUND) throw failure
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val (key, url) = workAddress(mangaUrlOrId)
        val document = fetchDocumentReusingRecent(url)
        val info = document.publicProps { it.obj("series")?.str("id") == key }?.obj("series")
            ?: throw structureChanged("Missing ProComic series record")
        if (!isImageSeries(info)) throw SourceException(SourceErrorKind.NOT_FOUND, id, url)
        return manga(info, key, url)?.copy(
            coverUrl = document.selectFirst("main img[alt]")?.absUrl("src")?.let(::https).orEmpty().ifBlank { cover(info) }
        ) ?: throw structureChanged("Missing ProComic series title")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val (key, url) = workAddress(mangaUrlOrId)
        val series = getMangaDetails(url)
        require(series.type in IMAGE_SERIES)
        val slug = url.substringAfterLast('/').removeSuffix("-$key")
        return chapterRows(key, series.type)
            .filter(::matchesLanguage)
            .mapNotNull { item ->
                val release = item.str("id").takeIf(ID::matches) ?: return@mapNotNull null
                val number = item.str("chapter_number").takeIf(CHAPTER_NUMBER::matches) ?: return@mapNotNull null
                val chapterUrl = "$baseUrl/$language/chapter/$slug-$number-$release"
                Chapter(
                    release, key, id, item.str("title").ifBlank { if (language == "ar") "الفصل $number" else "Chapter $number" },
                    number.toFloatOrNull() ?: -1f, chapterUrl,
                    dateUpload = parseIsoInstant(item.str("published_at")),
                    scanlator = item.str("translator"), language = language,
                    isLocked = LOCK_FIELDS.any(item::flag)
                )
            }
            .toList().mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    private fun chapterRows(key: String, type: String) = flow {
        val seen = hashSetOf<String>()
        var offset = 0
        for (page in 1..200) {
            val response = api("/api/public/$type/$key/chapters") {
                addQueryParameter("page", page.toString())
                addQueryParameter("limit", "30")
                addQueryParameter("order", "desc")
            }
            val rows = response.rows("data")
            val total = response.int("total") ?: throw structureChanged("Missing ProComic chapter count")
            var newRows = 0
            for (item in rows) {
                val release = item.str("id").takeIf(ID::matches) ?: continue
                if (item.str("content_id") != key || !seen.add(release)) continue
                newRows++
                emit(item)
            }
            offset += rows.size
            if (offset >= total) return@flow
            if (newRows == 0) break
        }
        throw structureChanged("ProComic returned an incomplete chapter list")
    }

    // A bounded record keeps the minimum page count tied to the chapter that supplied it.
    private val minimumRows = object : LinkedHashMap<String, Int>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 32
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val url = address(chapterUrlOrId, chapter = true)
        synchronized(minimumRows) { minimumRows.remove(url.toString()) }
        val chapter = url.pathSegments.last().substringAfterLast('-')
        val document = fetchDocument(url.toString())
        val reader = document.publicProps { it.str("chapterId") == chapter && it["images"] is JsonArray }
        if (reader == null) {
            if (document.publicProps { it.str("chapterId") == chapter && it.obj("options") != null } != null)
                throw SourceException(SourceErrorKind.LOCKED, id, url.toString())
            throw structureChanged("Missing public ProComic reader data")
        }
        val entries = reader.arr("images")
        val webUrl = url.toString()
        val protection = reader.obj("protectionV2")
        val publicCount = protection?.int("publicImageCount") ?: entries.size
        val deferred = reader.obj("deferredMedia")
        if (deferred != null && deferred.int("splitIndex") == entries.size) {
            // The initial list only contains the preview. Its length is not the full page count.
            // Request the public layout without supplying a fictitious expected count.
            synchronized(minimumRows) { minimumRows[webUrl] = entries.size + 1 }
            throw structureChanged("Public chapter rows are populated after scrolling")
        }
        if (deferred != null || publicCount < entries.size) {
            if (entries.isEmpty()) throw structureChanged("ProComic reader has no page rows")
            // This form declares the final count but initially exposes only the first rows.
            synchronized(minimumRows) { minimumRows[webUrl] = entries.size }
            return ChapterContent(emptyList(), withheldPageCount = entries.size, webUrl = webUrl)
        }
        if (entries.isEmpty() && publicCount <= 0) throw structureChanged("Missing ProComic page images")
        val appImages = reader.arr("appImages")
        val headers = imageRequestHeaders(webUrl)
        val pages = entries.mapIndexedNotNull { index, value ->
            val image = pageImage(value).ifBlank { pageImage(appImages.getOrNull(index)) }
            if (image.isBlank()) return@mapIndexedNotNull null
            Page(index, webUrl, image, headers)
        }
        return ChapterContent(pages, withheldPageCount = publicCount - pages.size, webUrl = webUrl)
    }

    override fun renderedChapterRequest(chapterUrl: String): RenderedChapterRequest? {
        val url = runCatching { address(chapterUrl, chapter = true) }.getOrNull() ?: return null
        // During loading or verification the final child is a status message, never a page.
        val minimum = synchronized(minimumRows) { minimumRows[url.toString()] } ?: return null
        val row = "[data-reader-image-row]"
        val plain = "div:has(> $row:last-child):has(> $row:nth-child(n+$minimum)) > $row"
        // After the site completes verification, the preview can be followed by a
        // separate canvas-based layout. Only accept it once a subsequent page is
        // on screen. A loading message or a three-image preview is not a chapter.
        val rendered = "div:has(> $row:first-child):has(> $row ~ div:not($row) canvas)" +
            ":has(> div:nth-child(n+$minimum)):has(> div:last-child) > div"
        return RenderedChapterRequest(url.toString(), "$plain, $rendered")
    }

    private fun pageImage(value: JsonElement?): String = when (value) {
        is JsonPrimitive -> https(value.content)
        is JsonObject -> https(value.str("desktop")).ifBlank { https(value.str("mobile")) }
        else -> ""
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
            contentLanguage = language, type = item.str("type"))
    }

    private fun isImageSeries(item: JsonObject): Boolean =
        item.str("type") in IMAGE_SERIES && !item.flag("isBlockedSeries")

    private fun matchesLanguage(item: JsonObject): Boolean = item.str("language").equals(language, ignoreCase = true)

    private fun workUrl(slug: String, key: String) = "$baseUrl/$language/$slug-$key"

    private fun cover(item: JsonObject) =
        https(firstText(item.obj("coverImageApp")?.str("desktop"), item.str("coverImage"), item.str("thumbnail")))

    private fun workAddress(raw: String): Pair<String, String> {
        val url = address(raw, chapter = false)
        return url.pathSegments.last().substringAfterLast('-') to url.toString()
    }

    private fun address(raw: String, chapter: Boolean): HttpUrl {
        val url = raw.toHttpUrlOrNull()?.takeIf { it.isHttps && it.port == 443 && it.username.isEmpty() &&
            it.password.isEmpty() && it.host in SITE_HOSTS } ?: throw structureChanged("Invalid ProComic address")
        val prefix = if (chapter) listOf(language, "chapter") else listOf(language)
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

    private fun findProps(value: JsonElement, match: (JsonObject) -> Boolean, depth: Int): JsonObject? {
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
        const val CATALOGUE_SIZE = "18"
        val SLUG = Regex("[a-z0-9][a-z0-9-]{0,240}")
        val WORK_PATH = Regex("[a-z0-9][a-z0-9.-]{0,267}-[0-9]{1,15}")
        val CHAPTER_NUMBER = Regex("[0-9]{1,8}(?:\\.[0-9]{1,5})?")
        val LOCK_FIELDS = listOf("lockedForever", "lockedByCoins", "lockedByShortlink", "lockedByExclusive")
        val IMAGE_SERIES = setOf("manga", "manhwa", "manhua")
        val SITE_HOSTS = setOf("procomic.pro", "www.procomic.pro", "procomic.net", "www.procomic.net")
    }
}

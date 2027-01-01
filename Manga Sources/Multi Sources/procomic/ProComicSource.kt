package com.pyramanga.sources.procomic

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
        val results = response.rows("data").mapNotNull { item ->
            catalogueWork(item) ?: publicSearchTitle(item, query.trim())
        }
        return Paginated(translatedWorks(results), page, page < pages)
    }

    // ProComic lists some public titles in search but withholds the artwork and details.
    // Keep only the matching title until the publisher authorizes the work page.
    private fun publicSearchTitle(item: JsonObject, query: String): Manga? {
        val metadata = item.obj("metadata") ?: return null
        if (!item.flag("isBlockedSeries") || item.str("type") !in IMAGE_SERIES ||
            metadata.str("viewStatus") != "public" ||
            !(metadata.flag("safeBrowsingBlocked") || item.flag("is_sensitive_image"))) return null
        val key = item.str("id").takeIf(ID::matches) ?: return null
        val slug = item.str("slug").takeIf(SLUG::matches) ?: return null
        val title = item.str("title").takeIf { it.contains(query, ignoreCase = true) } ?: return null
        return Manga(key, id, title, "", workUrl(slug, key), isAdult = true, type = item.str("type"))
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
                        val series = if (work.isAdult) loadSeries(work.url, reuse = false) else work
                        val origin = "https://${series.url.toHttpUrl().host}"
                        series.takeIf { chapterRows(it.id, it.type, origin).firstOrNull(::matchesLanguage) != null }
                    } catch (failure: SourceException) {
                        when {
                            failure.kind == SourceErrorKind.NOT_FOUND -> null
                            work.isAdult && failure.kind == SourceErrorKind.LOCKED -> work.copy(url = failure.detail)
                            else -> throw failure
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga = loadSeries(mangaUrlOrId, reuse = true)

    private suspend fun loadSeries(mangaUrlOrId: String, reuse: Boolean): Manga {
        val (key, original) = workAddress(mangaUrlOrId)
        suspend fun load(url: String) = if (reuse) fetchDocumentReusingRecent(url) else fetchDocument(url)
        val first = load(original)
        // Some work pages move to another official origin via a same-path HTML link.
        // Do not copy cookies across domains. Load the destination with its own session.
        val moved = first.selectFirst("a[href]")?.absUrl("href")?.toHttpUrlOrNull()?.takeIf {
            original.toHttpUrl().host == "procomic.pro" && it.host == "procomic.net" &&
                it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
                it.encodedPath == original.toHttpUrl().encodedPath && first.select("a[href]").size == 1
        }
        val url = moved?.newBuilder()?.query(null)?.fragment(null)?.build()?.toString() ?: original
        val document = if (moved == null) first else load(url)
        val props = document.publicProps { it.obj("series")?.str("id") == key }
            ?: throw structureChanged("Missing ProComic series record")
        val info = checkNotNull(props.obj("series"))
        if (props.flag("blocked") || props.flag("adultGate") || info.flag("safeBrowsingBlocked") ||
            info.obj("metadata")?.flag("safeBrowsingBlocked") == true) {
            if (reuse) clearTransientCache()
            // A signed-in public series may still have its sensitive artwork withheld.
            // Restrict this case to the visible heading and its foreground poster.
            val metadata = info.obj("metadata")
            val heading = document.selectFirst("main h1")?.text().orEmpty()
            if (props.str("adultGate") == "false" && metadata?.str("viewStatus") == "public" &&
                metadata.str("safeBrowsingEnabled") == "false" && metadata.flag("safeBrowsingBlocked") &&
                info.flag("is_sensitive_image") && isImageSeries(info) && heading.isNotBlank() &&
                document.selectFirst("a[href*='/login']") == null &&
                document.selectFirst("main a[href*='/chapter/']") != null) {
                val poster = document.select("main img[alt][src].object-cover").firstOrNull { image ->
                    image.attr("alt").trim() == heading && "aspect-[2/3]" in image.classNames() &&
                        (image.parents() + image).none { node ->
                            node.hasAttr("hidden") || node.attr("aria-hidden") == "true" ||
                                node.classNames().any {
                                // Backdrop filters only affect what is behind the poster.
                                val effect = it.substringAfterLast(':')
                                effect == "blur" || effect.startsWith("blur-") || it in setOf("hidden", "invisible", "opacity-0")
                            } ||
                                node.attr("style").lowercase().replace(" ", "").let { style ->
                                    "blur(" in style || "display:none" in style || "visibility:hidden" in style
                                }
                        }
                }?.absUrl("src")?.let(::https).orEmpty()
                return Manga(key, id, heading, poster, url, isAdult = true, contentLanguage = language, type = info.str("type"))
            }
            throw SourceException(SourceErrorKind.LOCKED, id, url)
        }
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
        val origin = "https://${series.url.toHttpUrl().host}"
        return chapterRows(key, series.type, origin)
            .filter(::matchesLanguage)
            .mapNotNull { item ->
                val release = item.str("id").takeIf(ID::matches) ?: return@mapNotNull null
                val number = item.str("chapter_number").takeIf(CHAPTER_NUMBER::matches) ?: return@mapNotNull null
                val chapterUrl = "$origin/$language/chapter/$slug-$number-$release"
                val locked = item.flag("lockedForever") || item.flag("is_locked") || item.flag("isLocked") ||
                    item.deniesChapterAccess() ||
                    (LOCK_FIELDS.any(item::flag) && !item.grantsChapterAccess())
                Chapter(
                    release, key, id, item.str("title").ifBlank { if (language == "ar") "الفصل $number" else "Chapter $number" },
                    number.toFloatOrNull() ?: -1f, chapterUrl,
                    dateUpload = parseIsoInstant(item.str("published_at")),
                    scanlator = item.str("translator"), language = language,
                    isLocked = locked, unlockAtMillis = item.proComicDeadline().takeIf { locked }
                )
            }
            .toList().mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    private fun chapterRows(key: String, type: String, origin: String = baseUrl) = flow {
        val seen = hashSetOf<String>()
        var offset = 0
        for (page in 1..200) {
            val response = api("/api/public/$type/$key/chapters", origin) {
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
        if (document.publicProps { it.str("chapterId") == chapter && it.obj("options") != null } != null ||
            document.selectFirst("a[href*='/login']") != null && document.title().let {
                it.contains("Safe Browsing", true) || it.contains("التصفح الآمن")
            }) throw SourceException(SourceErrorKind.LOCKED, id, url.toString())
        val reader = document.publicProps { it.str("chapterId") == chapter && it["images"] is JsonArray }
            ?: throw structureChanged("Missing public ProComic reader data")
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
        // Even a short, fully listed web chapter can require its original browser
        // session to display the images. Keep the public URLs for other clients.
        if (publicCount in 1..2000 && pages.size == publicCount && entries.size == publicCount) {
            synchronized(minimumRows) { minimumRows[webUrl] = publicCount }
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

    override fun imageRequestHeaders(pageUrl: String): Map<String, String> =
        mapOf("Referer" to "https://" + (pageUrl.toHttpUrlOrNull()?.host?.takeIf { it in SITE_HOSTS }
            ?: baseUrl.toHttpUrl().host) + "/")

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
        val segments = url.pathSegments.dropLastWhile(String::isEmpty)
        val key = segments.lastOrNull().orEmpty()
        // The work URL locale controls navigation labels, not which translations exist.
        // Chapter URLs, in contrast, must always belong to the selected edition.
        val path = segments.dropLast(1)
        val validPath = if (chapter) path == prefix else
            path.firstOrNull() in setOf("ar", "en") && (path.size == 1 || path.drop(1) == listOf("series"))
        require(validPath && WORK_PATH.matches(key)) { "Invalid ProComic path" }
        val host = url.host.removePrefix("www.")
        return baseUrl.toHttpUrl().newBuilder().host(host).encodedPath("/" + (prefix + key).joinToString("/")).build()
    }

    private suspend fun api(path: String, origin: String = baseUrl, params: HttpUrl.Builder.() -> Unit): JsonObject {
        val url = origin.toHttpUrl().newBuilder().encodedPath(path).apply(params).build()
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

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf("ar", "en").map { ProComicSource(client, it) }
}

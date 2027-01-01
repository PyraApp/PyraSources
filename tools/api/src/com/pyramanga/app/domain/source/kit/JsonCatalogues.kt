package com.pyramanga.app.domain.source.kit

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup

/** Sites whose own pages read a public JSON API. The API carries the complete chapter list and unlock times. */
abstract class JsonCatalogueSource(client: OkHttpClient, final override val id: String, final override val name: String,
    final override val baseUrl: String, protected val api: String, private val language: String) : HttpMangaSource(client) {
    override val type = SourceType.API
    override val lang = listOf(language)
    @Volatile private var genres: List<SourceGenre>? = null

    override fun defaultHeaders() = mapOf("Referer" to "$baseUrl/", "Accept" to "application/json")

    protected suspend fun json(path: String): JsonElement = fetchText("$api$path").let { body ->
        runCatching { Json.parseToJsonElement(body) }.getOrNull() ?: throw structureChanged("The API did not return JSON: $path")
    }
    protected suspend fun obj(path: String): JsonObject = json(path) as? JsonObject ?: throw structureChanged("Unexpected API answer: $path")

    protected fun slug(value: String): String = value.substringBefore('?').substringBefore('#').trimEnd('/')
        .let { if ("/series/" in it) it.substringAfter("/series/").substringBefore('/') else it.substringAfterLast('/') }
    protected fun workUrl(slug: String) = "$baseUrl/series/$slug"
    /** Chapter addresses are the identities saved in readers' libraries. */
    protected fun chapterUrl(slug: String, chapter: String) = "$baseUrl/series/$slug/$chapter"
    protected fun plain(html: String): String = Jsoup.parse(html.replace("\\r\\n", "\n").replace("\r\n", "\n").replace("\n", "<br>")).apply {
        select("br, p").forEach { it.after("\\n") } }.text().replace("\\n", "\n").replace(Regex("\\s*\\n\\s*"), "\n").trim()

    protected fun titleOf(row: JsonObject): String = row.str("title").trim().takeUnless { it == "null" }.orEmpty()

    protected abstract suspend fun loadGenres(): List<SourceGenre>
    override suspend fun getGenres(): List<SourceGenre> = genres ?: loadGenres().also { if (it.isNotEmpty()) genres = it }
    override fun workIdOf(url: String): String? = url.toHttpUrlOrNull()?.pathSegments?.takeIf { it.size >= 2 && it[0] == "series" }?.get(1)

    protected fun Manga.localized() = copy(contentLanguage = language)
    protected fun entry(slug: String, chapter: String, number: Double, title: String, created: String, locked: Boolean, unlockAt: Long?) =
        Chapter(chapterUrl(slug, chapter), slug, id, title.ifBlank { "" }, number.toFloat(), chapterUrl(slug, chapter),
            dateUpload = parseIsoInstant(created), isLocked = locked, language = language, unlockAtMillis = unlockAt.takeIf { locked })
}

/** Azora Manga, Vortex Scans and HiveToons publish through the same platform. */
class IkenSource(client: OkHttpClient, id: String, name: String, url: String, language: String) :
    JsonCatalogueSource(client, id, name, url, "https://api.${url.toHttpUrl().host}/api", language) {
    override val capabilities = SourceCapabilities(listOf(MangaSortOrder.LATEST, MangaSortOrder.POPULAR, MangaSortOrder.NEWEST),
        supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL, hasLockedChapters = true)

    override suspend fun loadGenres() = (json("/genres") as? kotlinx.serialization.json.JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .mapNotNull { row -> SourceGenre(row.str("id"), row.str("name").trim()).takeIf { it.id.isNotBlank() && it.name.isNotBlank() } }

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> = query(page,
        "&orderBy=" + when (sortOrder) { MangaSortOrder.POPULAR -> "totalViews"; MangaSortOrder.NEWEST -> "createdAt"; else -> "lastChapterAddedAt" } +
            genreId?.let { "&genreIds=${encodeQueryParam(it)}" }.orEmpty())

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> =
        if (query.isBlank()) Paginated(emptyList(), page, false) else query(page, "&searchTerm=${encodeQueryParam(query)}")

    private suspend fun query(page: Int, filter: String): Paginated<Manga> {
        val answer = obj("/query?page=$page&perPage=24$filter")
        if ("posts" !in answer) throw structureChanged("The catalogue API returned no posts field")
        val posts = answer.arr("posts").filterIsInstance<JsonObject>()
        return Paginated(posts.filterNot { it.flag("isNovel") }.map(::work), page, posts.isNotEmpty() && page * 24 < (answer.int("totalCount") ?: 0))
    }

    private fun work(post: JsonObject): Manga {
        val slug = post.str("slug").ifBlank { throw structureChanged("A work has no slug") }
        return Manga(slug, id, post.str("postTitle").trim(), post.str("featuredImage"), workUrl(slug), author = post.str("author").trim(),
            artist = post.str("artist").trim(), description = plain(post.str("postContent")),
            genres = post.arr("genres").filterIsInstance<JsonObject>().map { it.str("name").trim() }.filter(String::isNotBlank),
            status = PageMetadata.statusOf(post.str("seriesStatus")), rating = post.double("averageRating")?.toFloat()?.takeIf { it > 0 },
            lastUpdated = parseIsoInstant(post.str("lastChapterAddedAt")), type = post.str("seriesType").lowercase(),
            alternativeTitles = post.str("alternativeTitles").split('\n', '|').map(String::trim).filter { it.isNotBlank() && it != "null" }).localized()
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga =
        obj("/post?postSlug=${encodeQueryParam(slug(mangaUrlOrId))}").obj("post")?.let(::work) ?: throw structureChanged("The work is missing from the API answer")

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val slug = slug(mangaUrlOrId)
        val post = obj("/post?postSlug=${encodeQueryParam(slug)}").obj("post")?.str("id").orEmpty().ifBlank { throw structureChanged("The work has no API id") }
        val rows = mutableListOf<JsonObject>()
        var total: Int
        do {
            val answer = obj("/chapters?postId=$post&skip=${rows.size}&take=500&order=desc")
            val batch = answer.obj("post")?.arr("chapters").orEmpty().filterIsInstance<JsonObject>()
            total = answer.int("totalChapterCount") ?: batch.size
            rows += batch
        } while (batch.isNotEmpty() && rows.size < total)
        return rows.map { row ->
            val locked = row.flag("isLocked") && !row.flag("isAccessible") && !row.flag("chapterPurchased")
            entry(slug, row.str("slug"), row.double("number") ?: -1.0, titleOf(row), row.str("createdAt"), locked,
                chapterDeadline(row.str("unlockAt")).takeUnless { row.flag("isPermanentlyLocked") })
        }.distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    private val reader = HtmlCatalogueSource(client, ikenSeries(id, name, url, language))
    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent = reader.getChapterContent(chapterUrlOrId)
}

/** EzManga and Qi Manga publish through the same platform. */
class EzSource(client: OkHttpClient, id: String, name: String, url: String, api: String) : JsonCatalogueSource(client, id, name, url, api, "en") {
    override val capabilities = SourceCapabilities(listOf(MangaSortOrder.LATEST, MangaSortOrder.POPULAR, MangaSortOrder.NEWEST, MangaSortOrder.ALPHABETICAL),
        supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL, hasLockedChapters = true)

    override suspend fun loadGenres() = (json("/v1/series/genres") as? kotlinx.serialization.json.JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .mapNotNull { row -> SourceGenre(row.str("slug"), row.str("name").trim()).takeIf { it.id.isNotBlank() && it.name.isNotBlank() } }

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> = list("/v1/series?page=$page&sort=" + when (sortOrder) {
        MangaSortOrder.POPULAR -> "popular"; MangaSortOrder.NEWEST -> "newest"; MangaSortOrder.ALPHABETICAL -> "alphabetical"; else -> "latest"
    } + genreId?.let { "&genre=${encodeQueryParam(it)}" }.orEmpty(), page)

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> =
        if (query.isBlank()) Paginated(emptyList(), page, false) else list("/v1/series/search?q=${encodeQueryParam(query)}&page=$page", page)

    private suspend fun list(path: String, page: Int): Paginated<Manga> {
        val answer = obj(path)
        if ("data" !in answer) throw structureChanged("The catalogue API returned no data field")
        return Paginated(answer.arr("data").filterIsInstance<JsonObject>().filterNot { it.str("type").equals("novel", true) }.map(::work), page, answer.int("next") != null)
    }

    private fun work(row: JsonObject): Manga {
        val slug = row.str("slug").ifBlank { throw structureChanged("A work has no slug") }
        return Manga(slug, id, row.str("title").trim(), row.str("cover").takeIf { it.startsWith("https://") }.orEmpty(), workUrl(slug),
            author = row.str("author").trim().takeUnless { it == "null" }.orEmpty(), artist = row.str("artist").trim().takeUnless { it == "null" }.orEmpty(),
            description = plain(row.str("description")), genres = row.arr("genres").filterIsInstance<JsonObject>().map { it.str("name").trim() }.filter(String::isNotBlank),
            status = PageMetadata.statusOf(row.str("status")), type = row.str("type").lowercase(),
            alternativeTitles = row.str("alternativeTitles").split(',').map(String::trim).filter { it.isNotBlank() && it != "null" }).localized()
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga = work(obj("/v1/series/${slug(mangaUrlOrId)}"))

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val slug = slug(mangaUrlOrId)
        val rows = mutableListOf<JsonObject>()
        val seen = hashSetOf<String>()
        var cursor = ""
        do {
            val answer = obj("/v2/series/$slug/chapters?limit=100" + if (cursor.isEmpty()) "" else "&cursor=${encodeQueryParam(cursor)}")
            rows += answer.arr("data").filterIsInstance<JsonObject>()
            cursor = answer.str("nextCursor").takeIf { answer.flag("hasMore") && seen.add(it) }.orEmpty()
        } while (cursor.isNotEmpty())
        return rows.map { row ->
            val free = chapterDeadline(row.str("becameFreeAt"))
            entry(slug, row.str("slug"), row.double("number") ?: -1.0, titleOf(row), row.str("createdAt"),
                row.flag("requiresPurchase"), free?.takeIf { it > System.currentTimeMillis() })
        }.distinctBy(Chapter::id).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val path = chapterUrlOrId.toHttpUrlOrNull()?.pathSegments?.takeIf { it.size >= 3 && it[0] == "series" } ?: throw structureChanged("Invalid chapter address")
        val chapter = obj("/v1/series/${path[1]}/chapters/${path[2]}")
        if (chapter.flag("requiresPurchase")) throw SourceException(SourceErrorKind.LOCKED, id, "This chapter requires access on $name")
        val images = chapter.arr("images").filterIsInstance<JsonObject>().sortedBy { it.int("order") ?: 0 }.map { it.str("url") }
        if (images.isEmpty()) throw structureChanged("The chapter has no images")
        val pages = images.mapIndexedNotNull { index, image -> image.takeIf { it.startsWith("https://") }?.let { Page(index, chapterUrlOrId, it, imageRequestHeaders(chapterUrlOrId)) } }
        return ChapterContent(pages, images.size - pages.size, chapterUrlOrId)
    }
}

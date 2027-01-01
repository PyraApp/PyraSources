package com.pyramanga.sources.kuaikan

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.ChapterContent
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

class KuaikanSource(client: OkHttpClient) : HttpMangaSource(client) {
    override val id = "kuaikan"
    override val name = "Kuaikan Comics"
    override val baseUrl = "https://www.kuaikanmanhua.com"
    override val lang = listOf("zh")
    override val type = SourceType.HTML
    override val capabilities = SourceCapabilities(listOf(LATEST, POPULAR), false, false, PageAccess.FULL, hasLockedChapters = true)

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> {
        require(page > 0 && sortOrder in capabilities.sortOrders && genreId == null)
        val sort = if (sortOrder == POPULAR) 2 else 3
        val doc = fetchDocument("/tag/0?region=1&pays=0&state=0&sort=$sort&page=$page")
        val data = state(doc).arr("dataList").filterIsInstance<JsonObject>()
        val items = data.mapNotNull { row ->
            val itemId = row.str("id").takeIf { it.matches(NUMERIC) } ?: return@mapNotNull null
            val title = row.str("title").takeIf(String::isNotBlank) ?: return@mapNotNull null
            Manga(itemId, id, title, row.str("vertical_image_url"), workUrl(itemId), contentLanguage = "zh")
        }.distinctBy(Manga::id)
        val lastPage = doc.select("ul.pagination li a").mapNotNull { it.text().toIntOrNull() }.maxOrNull() ?: page
        return Paginated(items, page, items.isNotEmpty() && page < lastPage)
    }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> = Paginated(emptyList(), page, false)

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga {
        val key = key(mangaUrlOrId, "topic")
        val data = workState(key)
        val row = data.obj("topic_info") ?: data.obj("topicInfo") ?: throw structureChanged("Kuaikan work information is missing")
        val title = row.str("title").takeIf(String::isNotBlank) ?: throw structureChanged("Kuaikan title is missing")
        return Manga(key, id, title, row.str("vertical_image_url"), workUrl(key), author = row.obj("user")?.str("nickname").orEmpty(),
            description = row.str("description"), status = when (row.str("update_status")) {
                "连载中" -> MangaStatus.ONGOING
                "已完结" -> MangaStatus.COMPLETED
                else -> MangaStatus.UNKNOWN
            }, contentLanguage = "zh")
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val key = key(mangaUrlOrId, "topic")
        val data = workState(key)
        val candidate = data.arr("comics").ifEmpty { data.arr("comicList") }.ifEmpty { data.obj("topic_info")?.arr("comics").orEmpty() }
        if (candidate.isEmpty()) throw structureChanged("Kuaikan chapter list is missing")
        return candidate.filterIsInstance<JsonObject>().mapNotNull { row ->
            val item = row.str("id").takeIf { it.matches(NUMERIC) } ?: return@mapNotNull null
            val title = row.str("title").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val date = row.long("created_at") ?: 0L
            val paid = row.str("can_view") in setOf("false", "0") || row.deniesChapterAccess() || row.flag("locked") || row.flag("need_vip") || row.flag("is_pay_comic") && !row.flag("is_free") && !row.grantsChapterAccess()
            Chapter(item, key, id, title, parseChapterNumber(title), chapterUrl(item),
                dateUpload = if (date < 100_000_000_000L) date * 1000 else date,
                isLocked = paid, unlockAtMillis = row.chapterDeadline().takeIf { paid }, language = "zh")
        }.distinctBy(Chapter::id).asReversed().mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent {
        val key = key(chapterUrlOrId, "comic")
        val url = chapterUrl(key)
        val document = fetchDocument(url)
        val data = state(document)
        val comic = data.obj("comicInfo") ?: data.obj("res")?.obj("data")?.obj("comic_info")
            ?: throw structureChanged("Kuaikan chapter data is missing")
        if (comic.flag("is_ip_block") || comic.str("can_view") in setOf("false", "0") || comic.deniesChapterAccess() || comic.flag("locked") || comic.flag("need_vip") || comic.flag("is_pay_comic") && !comic.flag("is_free") && !comic.grantsChapterAccess())
            throw SourceException(SourceErrorKind.LOCKED, id, "Kuaikan requires access for this chapter")
        val images = comic.arr("comicImages")
        if (images.isEmpty() && data.str("id") == key && comic.str("id") == key) {
            // Mobile Nuxt assigns the images dynamically, but also publishes ordered image elements.
            val rows = document.select("img.imgag")
            val pages = rows.mapIndexedNotNull { index, image ->
                val address = image.absUrl("data-src").ifBlank { image.absUrl("src") }
                if (address.toHttpUrlOrNull()?.isHttps != true) null
                else Page(index, url, address, imageRequestHeaders(url))
            }
            if (pages.isNotEmpty()) {
                val count = maxOf(rows.size, comic.arr("comic_images").size)
                return ChapterContent(pages, count - pages.size, url)
            }
        }
        if (images.isEmpty()) throw structureChanged("Kuaikan reader pages are missing")
        val pages = images.mapIndexedNotNull { index, entry ->
            val row = entry as? JsonObject ?: return@mapIndexedNotNull null
            firstText(row.str("url"), row.str("imageUrl")).takeIf { it.toHttpUrlOrNull()?.isHttps == true }
                ?.let { Page(index, url, it, imageRequestHeaders(url)) }
        }
        return ChapterContent(pages, images.size - pages.size, url)
    }

    private suspend fun workState(key: String): JsonObject {
        val data = state(fetchDocumentReusingRecent(workUrl(key)))
        return data.obj("res")?.obj("data") ?: data.takeIf { it.obj("topicInfo")?.str("id") == key }
            ?: throw structureChanged("Kuaikan work data is missing")
    }

    private fun state(document: Document): JsonObject {
        val script = document.select("script").firstNotNullOfOrNull { it.data().takeIf { text ->
            text.startsWith("window.__NUXT__=(function(") && text.length <= 2_000_000
        } } ?: throw structureChanged("Kuaikan site metadata is missing")
        return runCatching { PackedNuxtData.read(script).arr("data").firstOrNull() as? JsonObject }
            .getOrNull() ?: throw structureChanged("Kuaikan site metadata changed")
    }

    private fun workUrl(key: String) = "$baseUrl/web/topic/$key"
    private fun chapterUrl(key: String) = "$baseUrl/web/comic/$key"

    private fun key(raw: String, path: String): String {
        val url = raw.toHttpUrlOrNull()
        val value = if (url == null) raw else if (url.isHttps && url.host == "www.kuaikanmanhua.com" &&
            url.pathSegments.take(2) == listOf("web", path)) url.pathSegments.getOrNull(2).orEmpty() else ""
        return value.takeIf { it.matches(NUMERIC) } ?: throw structureChanged("Invalid Kuaikan identity")
    }

    companion object {
        private val NUMERIC = Regex("[0-9]{1,15}")
    }
}

/** Reads Nuxt's public data literal without executing JavaScript. */
private object PackedNuxtData {
    fun read(script: String): JsonObject {
        val start = script.indexOf("function(") + "function(".length
        val paramsEnd = script.indexOf(')', start)
        val names = script.substring(start, paramsEnd).split(',')
        val bodyStart = script.indexOf("return {", paramsEnd) + "return ".length
        val bounds = Literal(script, bodyStart)
        bounds.value()
        bounds.requireToken('}')
        bounds.requireToken('(')
        val arguments = mutableListOf<JsonElement>()
        while (!bounds.token(')')) {
            if (arguments.isNotEmpty()) bounds.requireToken(',')
            arguments += bounds.value()
        }
        require(arguments.size == names.size)
        return Literal(script, bodyStart, names.zip(arguments).toMap()).value() as JsonObject
    }

    private class Literal(private val text: String, private var offset: Int, private val aliases: Map<String, JsonElement> = emptyMap()) {
        fun value(depth: Int = 0): JsonElement {
            require(depth < 80)
            skip()
            return when (text[offset]) {
                '[' -> {
                    offset++
                    val items = mutableListOf<JsonElement>()
                    while (!token(']')) {
                        if (items.isNotEmpty()) requireToken(',')
                        items += value(depth + 1)
                    }
                    JsonArray(items)
                }
                '{' -> {
                    offset++
                    val fields = linkedMapOf<String, JsonElement>()
                    while (!token('}')) {
                        if (fields.isNotEmpty()) requireToken(',')
                        skip()
                        val key = if (text[offset] == '"') quoted().content else symbol()
                        requireToken(':')
                        fields[key] = value(depth + 1)
                    }
                    JsonObject(fields)
                }
                '"' -> quoted()
                '-', in '0'..'9' -> {
                    val from = offset++
                    while (offset < text.length && (text[offset].isDigit() || text[offset] in ".+-eE")) offset++
                    Json.parseToJsonElement(text.substring(from, offset))
                }
                else -> when (val name = symbol()) {
                    "true" -> JsonPrimitive(true)
                    "false" -> JsonPrimitive(false)
                    "null", "undefined" -> JsonNull
                    "void" -> { requireToken('0'); JsonNull }
                    "Array" -> {
                        requireToken('(')
                        val count = value(depth + 1).toString().toInt()
                        require(count in 0..5000)
                        requireToken(')')
                        JsonArray(List(count) { JsonNull })
                    }
                    else -> aliases[name] ?: JsonNull
                }
            }
        }

        private fun quoted(): JsonPrimitive {
            val from = offset++
            while (offset < text.length) {
                when (text[offset++]) {
                    '\\' -> offset++
                    '"' -> return Json.parseToJsonElement(text.substring(from, offset)) as JsonPrimitive
                }
            }
            error("Unterminated string")
        }

        private fun symbol(): String {
            val from = offset
            while (offset < text.length && (text[offset].isLetterOrDigit() || text[offset] == '_' || text[offset] == '$')) offset++
            require(offset > from)
            return text.substring(from, offset)
        }

        fun token(character: Char): Boolean {
            skip()
            if (text.getOrNull(offset) != character) return false
            offset++
            return true
        }

        fun requireToken(character: Char) { require(token(character)) { "Missing $character at $offset: ${text.substring(offset, (offset + 48).coerceAtMost(text.length))}" } }

        private fun skip() {
            while (text.getOrNull(offset)?.isWhitespace() == true) offset++
        }
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(KuaikanSource(client))
}

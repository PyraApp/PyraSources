package com.pyramanga.sources.syosetu

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

private val genres = linkedMapOf("101" to "異世界〔恋愛〕", "102" to "現実世界〔恋愛〕", "201" to "ハイファンタジー", "202" to "ローファンタジー", "301" to "純文学",
    "302" to "ヒューマンドラマ", "303" to "歴史", "304" to "推理", "305" to "ホラー", "306" to "アクション", "307" to "コメディー", "401" to "VRゲーム", "402" to "宇宙", "403" to "空想科学", "404" to "パニック")

/** Shōsetsuka ni Narō, where authors publish their own web novels. Lists come from its public API. */
class SyosetuSource(client: OkHttpClient) : HttpMangaSource(client), NovelSource {
    override val id = "syosetu"
    override val name = "小説家になろう"
    override val baseUrl = "https://ncode.syosetu.com"
    override val type = SourceType.BOTH
    override val lang = listOf("ja")
    override val capabilities = SourceCapabilities(listOf(MangaSortOrder.POPULAR, MangaSortOrder.LATEST, MangaSortOrder.NEWEST),
        supportsSearch = true, supportsGenreFilter = true, pageAccess = PageAccess.FULL)

    override suspend fun getGenres() = com.pyramanga.sources.syosetu.genres.map { (id, name) -> SourceGenre(id, name) }
    private fun code(value: String) = Regex("(?i)n\\d+[a-z]+").find(value)?.value?.lowercase() ?: throw structureChanged("Invalid novel address")
    override fun workIdOf(url: String) = runCatching { code(url) }.getOrNull()

    private suspend fun query(filter: String): List<JsonObject> {
        val body = fetchText("https://api.syosetu.com/novelapi/api/?out=json&of=t-n-w-s-k-g-nt-e-ga-gl$filter")
        return (runCatching { Json.parseToJsonElement(body) as? JsonArray }.getOrNull() ?: throw structureChanged("The novel API did not return JSON"))
            .drop(1).filterIsInstance<JsonObject>()
    }
    private suspend fun list(page: Int, filter: String): Paginated<Manga> = query("&lim=20&st=${(page - 1) * 20 + 1}$filter").map(::work).let { Paginated(it, page, it.size == 20) }

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> = list(page, "&order=" + when (sortOrder) {
        MangaSortOrder.LATEST -> "new"; MangaSortOrder.NEWEST -> "ncodedesc"; else -> "weekly" } + genreId?.takeIf(genres::containsKey)?.let { "&genre=$it" }.orEmpty())
    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> =
        if (query.isBlank()) Paginated(emptyList(), page, false) else list(page, "&title=1&order=hyoka&word=${encodeQueryParam(query)}")

    private fun work(row: JsonObject): Manga {
        val code = row.str("ncode").lowercase().ifBlank { throw structureChanged("A novel has no code") }
        return Manga(code, id, row.str("title"), "", "$baseUrl/$code/", author = row.str("writer"), description = row.str("story").trim(),
            genres = listOfNotNull(genres[row.str("genre")]) + row.str("keyword").split(' ').filter(String::isNotBlank).take(8),
            status = if (row.int("noveltype") == 2 || row.int("end") == 0) MangaStatus.COMPLETED else MangaStatus.ONGOING, type = "novel", contentLanguage = "ja")
    }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga = query("&ncode=${code(mangaUrlOrId)}").firstOrNull()?.let(::work)
        ?: throw SourceException(SourceErrorKind.NOT_FOUND, id, "The novel no longer exists")

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val code = code(mangaUrlOrId)
        val rows = mutableListOf<Chapter>()
        var page = 1
        while (true) {
            val document = fetchDocument("/$code/?p=$page")
            val episodes = document.select(".p-eplist__sublist")
            if (episodes.isEmpty() && page == 1) {
                if (document.selectFirst(".p-novel__body, .js-novel-text") == null) throw structureChanged("Neither an episode list nor a one-page novel")
                return listOf(Chapter("$code/", code, id, document.select(".p-novel__title").text(), 1f, "$baseUrl/$code/", language = "ja", sourceOrder = 0))
            }
            for (row in episodes) {
                val link = row.selectFirst("a[href]") ?: continue
                val number = link.attr("href").trimEnd('/').substringAfterLast('/').toFloatOrNull() ?: continue
                rows += Chapter("$code/${number.toInt()}", code, id, link.text().trim(), number, "$baseUrl/$code/${number.toInt()}/",
                    dateUpload = PublishedDate.parse(row.selectFirst(".p-eplist__update")?.ownText()), language = "ja")
            }
            if (document.selectFirst("a.c-pager__item--next") == null || episodes.isEmpty()) break
            page++
        }
        return rows.distinctBy(Chapter::id).asReversed().mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    override suspend fun getText(chapterUrlOrId: String): NovelText {
        val url = if (chapterUrlOrId.startsWith("http")) chapterUrlOrId else "$baseUrl/${chapterUrlOrId.trimEnd('/')}/"
        val document = fetchDocument(url)
        val bodies = document.select(".p-novel__text").ifEmpty { throw structureChanged("The episode text is missing") }
        return NovelText(bodies.flatMapIndexed { index, body -> (if (index > 0) listOf(NovelBlock.Break) else emptyList()) + NovelMarkup.blocks(body) }, url,
            document.selectFirst(".p-novel__subtitle-episode, .p-novel__title")?.text().orEmpty())
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(SyosetuSource(client))
}

package com.pyramanga.app.domain.source.kit

import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.ChapterContent
import com.pyramanga.app.domain.model.Manga
import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.model.Paginated
import com.pyramanga.app.domain.source.ContentKind
import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Remembers the documents one call downloaded, so a repair never downloads them again. */
class FetchTrace : AbstractCoroutineContextElement(FetchTrace) {
    companion object Key : CoroutineContext.Key<FetchTrace>

    private val documents = ArrayDeque<Pair<String, String>>()

    @Synchronized fun record(url: String, body: String) {
        if (body.length > 6_000_000 || !body.take(2_000).contains('<')) return
        documents.addLast(url to body)
        while (documents.size > 3) documents.removeFirst()
    }

    @Synchronized fun latestFirst(): List<Pair<String, String>> = documents.asReversed().toList()
}

/** The host keeps saved identities, so repaired lists stay attached to the reader's progress. */
interface RepairJournal {
    suspend fun chapterIdForUrl(sourceId: String, url: String): String? = null
    fun repaired(sourceId: String, stage: String) = Unit

    object None : RepairJournal
}

/**
 * Gives every source, present and future, a second way to read its site. The source's own parser always
 * runs first. Only when it reports [SourceErrorKind.STRUCTURE_CHANGED] is the page read by its shape.
 */
open class SelfHealingSource protected constructor(val origin: MangaSource, private val journal: RepairJournal) : MangaSource by origin {

    private val language get() = origin.lang.first()

    override suspend fun browseManga(page: Int, sortOrder: MangaSortOrder, genreId: String?): Paginated<Manga> =
        repair("catalogue", { origin.browseManga(page, sortOrder, genreId) }) { document ->
            LayoutHealer.works(document, id, language, identify = ::workIdOf)
                ?.let { Paginated(it, page, LayoutHealer.hasNextPage(document, page)) }
        }

    override suspend fun searchManga(query: String, page: Int): Paginated<Manga> =
        repair("search", { origin.searchManga(query, page) }) { document ->
            val words = query.lowercase().split(Regex("\\W+")).filter { it.length > 2 }
            // Fewer results are normal in a search, so a match must also mention the requested words.
            LayoutHealer.works(document, id, language, minimum = 1, identify = ::workIdOf)
                ?.filter { work -> words.isEmpty() || words.any { it in work.title.lowercase() } }?.takeIf { it.isNotEmpty() }
                ?.let { Paginated(it, page, LayoutHealer.hasNextPage(document, page)) }
        }

    override suspend fun getMangaDetails(mangaUrlOrId: String): Manga =
        repair("details", { origin.getMangaDetails(mangaUrlOrId) }) { document ->
            val url = document.location()
            workIdOf(url)?.let { LayoutHealer.details(document, id, it, url, language) }
        }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> =
        repair("chapters", { origin.getChapterList(mangaUrlOrId) }, suspicious = List<Chapter>::isEmpty) { document ->
            val url = document.location()
            workIdOf(url)?.let { LayoutHealer.chapters(document, url, id, it, language) }?.map { chapter ->
                journal.chapterIdForUrl(id, chapter.url)?.let { chapter.copy(id = it) } ?: chapter
            }
        }

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent = try {
        origin.getChapterContent(chapterUrlOrId)
    } catch (failure: SourceException) {
        // The same failure is how a source asks for its own reader to be opened in the browser engine.
        // The host tries that first and calls recoverPages only if the browser finds nothing either.
        if (failure.kind != SourceErrorKind.STRUCTURE_CHANGED ||
            (origin as? RenderedChapterSource)?.renderedChapterRequest(chapterUrlOrId) != null) throw failure
        recoverPages(chapterUrlOrId)
    }

    /** Reads the reader page by its shape after every declared way of opening it has failed. */
    suspend fun recoverPages(chapterUrl: String): ChapterContent = repair("pages", { origin.getChapterContent(chapterUrl) }) { document ->
        val url = document.location()
        LayoutHealer.pageImages(document)?.let { images ->
            ChapterContent(images.mapIndexed { index, image -> Page(index, url, image, imageRequestHeaders(url)) }, 0, url)
        }
    }

    private suspend fun <T> repair(stage: String, primary: suspend () -> T, suspicious: (T) -> Boolean = { false },
        read: suspend (Document) -> T?): T {
        val trace = FetchTrace()
        val outcome = try {
            Result.success(withContext(trace) { primary() })
        } catch (failure: SourceException) {
            if (failure.kind != SourceErrorKind.STRUCTURE_CHANGED) throw failure
            Result.failure(failure)
        }
        if (outcome.isSuccess && !suspicious(outcome.getOrThrow())) return outcome.getOrThrow()
        for ((url, body) in trace.latestFirst()) {
            val result = withContext(Dispatchers.Default) { read(Jsoup.parse(body, url)) } ?: continue
            journal.repaired(id, stage)
            return result
        }
        // An empty answer without readable evidence stays the source's own answer.
        return outcome.getOrThrow()
    }

    private class Rendered(source: MangaSource, layout: RenderedChapterSource, journal: RepairJournal) :
        SelfHealingSource(source, journal), RenderedChapterSource by layout

    companion object {
        fun wrap(source: MangaSource, journal: RepairJournal = RepairJournal.None): MangaSource = when {
            source is SelfHealingSource || source.kind != ContentKind.MANGA -> source
            source is RenderedChapterSource -> Rendered(source, source, journal)
            else -> SelfHealingSource(source, journal)
        }
    }
}

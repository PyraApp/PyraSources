package com.pyramanga.app.domain.source.kit

import com.pyramanga.app.domain.model.MangaStatus
import com.pyramanga.app.domain.source.AnimeSource
import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.NovelSource
import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import kotlinx.coroutines.CancellationException

/** What a source really returned on one journey from its catalogue to an open entry. */
data class SourceReport(
    val sourceId: String,
    /** The last stage reached. "done" means the whole journey worked. */
    val stage: String,
    val works: Int = 0,
    val entries: Int = 0,
    val locked: Int = 0,
    /** Locked entries for which the source publishes an opening time. */
    val scheduled: Int = 0,
    val units: Int = 0,
    val withheld: Int = 0,
    val searchFound: Boolean? = null,
    /** Fields the source left empty, by name. */
    val missing: List<String> = emptyList(),
    val timings: Map<String, Long> = emptyMap(),
    val error: String? = null
) {
    val healthy get() = stage == "done"
}

/** Runs the same journey a reader takes. It writes nothing and opens no locked entry. */
suspend fun auditSource(source: MangaSource, openContent: Boolean = true): SourceReport {
    var report = SourceReport(source.id, "catalogue")
    val missing = linkedSetOf<String>()
    suspend fun <T> timed(stage: String, block: suspend () -> T): T {
        report = report.copy(stage = stage)
        val start = System.nanoTime()
        return block().also { report = report.copy(timings = report.timings + (stage to (System.nanoTime() - start) / 1_000_000)) }
    }
    return try {
        val works = timed("catalogue") { source.browseManga(1, source.capabilities.defaultSortOrder) }.items
        report = report.copy(works = works.size)
        check(works.isNotEmpty()) { "empty catalogue" }
        check(works.none { it.title.isBlank() }) { "${works.count { it.title.isBlank() }} of ${works.size} works have no title" }
        if (works.any { it.coverUrl.isBlank() }) missing += "cover ×${works.count { it.coverUrl.isBlank() }}"
        for (candidate in works.take(4)) {
            val work = timed("details") { source.getMangaDetails(candidate.url) }
            check(work.id == candidate.id) { "work identity changed: ${candidate.id} → ${work.id}" }
            check(work.title.isNotBlank()) { "the work page has no title" }
            val chapters = timed("entries") { source.getChapterList(work.url) }
            check(chapters.distinctBy { it.id }.size == chapters.size) { "duplicate entry IDs" }
            val open = chapters.filterNot { it.isLocked }
            report = report.copy(entries = chapters.size, locked = chapters.size - open.size,
                scheduled = chapters.count { it.unlockAtMillis != null })
            if (work.description.isBlank()) missing += "description"
            if (work.author.isBlank()) missing += "author"
            if (work.genres.isEmpty()) missing += "genres"
            if (work.status == MangaStatus.UNKNOWN) missing += "status"
            if (chapters.isNotEmpty() && chapters.all { it.dateUpload == 0L }) missing += "dates"
            if (chapters.any { it.number < 0 }) missing += "numbers ×${chapters.count { it.number < 0 }}"
            if (open.isEmpty()) continue
            if (source.capabilities.supportsSearch && report.searchFound == null) {
                try {
                    val found = timed("search") { source.searchManga(work.title, 1) }.items.any { it.id == work.id }
                    report = report.copy(searchFound = found)
                } catch (failure: SourceException) {
                    // A site may guard only its search. The rest of the journey still deserves an answer.
                    if (failure.kind != SourceErrorKind.PROTECTION) throw failure
                    missing += "search (needs the site's own check)"
                }
            }
            if (openContent) timed("content") {
                val url = open.first().url
                when (source) {
                    is AnimeSource -> {
                        val servers = source.getServers(url)
                        report = report.copy(units = servers.size)
                        check(servers.isNotEmpty()) { "no server" }
                        if (servers.any { it.quality.isBlank() }) missing += "quality"
                        if (servers.none { it.sizeBytes != null }) missing += "size"
                        source.openServer(url, servers.first())
                    }
                    is NovelSource -> report = report.copy(units = source.getText(url).blocks.size)
                    else -> try {
                        val content = source.getChapterContent(url)
                        report = report.copy(units = content.pages.size, withheld = content.withheldPageCount)
                    } catch (failure: SourceException) {
                        // The page may exist only in the site's own reader. The host renders it in the browser engine.
                        if (failure.kind != SourceErrorKind.STRUCTURE_CHANGED || source !is RenderedChapterSource) throw failure
                        report = report.copy(withheld = -1)
                    }
                }
            }
            return report.copy(stage = "done", missing = missing.toList())
        }
        report.copy(error = "no open entry in the first ${minOf(4, works.size)} works", missing = missing.toList())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val kind = (failure as? SourceException)?.let { it.kind.name + (it.httpCode?.let { code -> " $code" } ?: "") }
        report.copy(error = listOfNotNull(kind, failure.message?.take(160)).joinToString(": "), missing = missing.toList())
    }
}

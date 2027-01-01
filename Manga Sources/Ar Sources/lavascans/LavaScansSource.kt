package com.pyramanga.sources.lavascans

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient
import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.source.SourceException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

class LavaScansSource(client: OkHttpClient) : HtmlCatalogueSource(client,
    themesia("lavascans", "Lava Scans", "https://lavascans.com", "ar", chapterLinks = "a.ch-main-anchor",
        cover = ".lh-cover img, .lh-thumb img", pages = "#readerarea img", chapterLock = ".locked",
        cards = ".card-v-inner, .legend-inner, .sres-card, .bsx", browserCatalogue = true)
) {
    private data class ChapterSchedule(val unlockAt: Long?, val expiresAt: Long)
    private val chapterSchedules = LinkedHashMap<String, ChapterSchedule>(32, .75f, true)
    private val chapterRequests = Semaphore(4)

    override suspend fun clearTransientCache() {
        super.clearTransientCache()
        synchronized(chapterSchedules) { chapterSchedules.clear() }
    }

    override suspend fun getChapterList(mangaUrlOrId: String): List<Chapter> {
        val chapters = super.getChapterList(mangaUrlOrId)
        val locked = chapters.filter { it.isLocked && it.unlockAtMillis == null }
        if (locked.isEmpty()) return chapters
        val deadlines = coroutineScope {
            // Keep catalogue loading bounded even for series with hundreds of locked rows.
            // Subsequent refreshes reuse the completed checks and advance through pending ones.
            val pending = locked.filter { chapter ->
                synchronized(chapterSchedules) { (chapterSchedules[chapter.url]?.expiresAt ?: 0) <= System.currentTimeMillis() }
            }
            pending.take(4).map { chapter -> async { fetchChapterDeadline(chapter.url) } }.awaitAll()
            synchronized(chapterSchedules) {
                val now = System.currentTimeMillis()
                locked.associate { chapter -> chapter.id to chapterSchedules[chapter.url]?.takeIf { it.expiresAt > now }?.unlockAt }
            }
        }
        return chapters.map { chapter ->
            deadlines[chapter.id]?.let { chapter.copy(unlockAtMillis = it) } ?: chapter
        }
    }

    private suspend fun fetchChapterDeadline(url: String): Long? = chapterRequests.withPermit {
        val previous = synchronized(chapterSchedules) { chapterSchedules[url] }
        if (previous != null && previous.expiresAt > System.currentTimeMillis()) return@withPermit previous.unlockAt
        val schedule = try {
            withTimeoutOrNull(6_000L) {
                val document = fetchDocument(url)
                val card = document.selectFirst(".lock-card") ?: return@withTimeoutOrNull null
                val hasCountdown = card.selectFirst("#countdown-timer, .countdown-timer") != null
                val unlockAt = card.chapterDeadline() ?: if (hasCountdown) document.select("script").firstNotNullOfOrNull { script ->
                    val content = script.data()
                    RELEASE_TIME.find(content)?.groupValues?.get(1)?.let(::chapterDeadline)
                } else null
                if (hasCountdown && unlockAt == null) return@withTimeoutOrNull null
                val now = System.currentTimeMillis()
                ChapterSchedule(unlockAt, minOf(now + 300_000L, unlockAt?.takeIf { it > now } ?: Long.MAX_VALUE))
            }
        } catch (_: SourceException) {
            null
        }
        if (schedule == null) return@withPermit previous?.unlockAt
        synchronized(chapterSchedules) {
            chapterSchedules[url] = schedule
            if (chapterSchedules.size > 512) chapterSchedules.remove(chapterSchedules.keys.first())
        }
        schedule.unlockAt
    }

    private companion object {
        val RELEASE_TIME = Regex("""\b(?:const|let|var)\s+releaseTime\s*=\s*['"]?(\d{10}|\d{13})['"]?\s*(?:\*\s*1000\s*)?(?:;|$)""")
    }
}

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(LavaScansSource(client))
}

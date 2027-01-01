package com.pyramanga.tests

import com.pyramanga.app.domain.model.MangaStatus
import com.pyramanga.app.domain.source.kit.PageMetadata
import com.pyramanga.app.domain.source.kit.PublishedDate
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class PageMetadataTest {
    private val now = Instant.parse("2026-12-31T12:00:00Z").toEpochMilli()
    private fun ago(days: Long) = now - days * 86_400_000L
    private fun day(value: String) = Instant.parse("${value}T00:00:00Z").toEpochMilli()

    @Test fun `relative dates are read in every source language`() {
        for (text in listOf("3 days ago", "منذ 3 أيام", "قبل ٣ أيام", "hace 3 días", "3日前", "3 天前", "3일 전")) assertEquals(text, ago(3), PublishedDate.parse(text, now))
        assertEquals(ago(2), PublishedDate.parse("منذ يومين", now))
        assertEquals(now - 5 * 3_600_000L, PublishedDate.parse("5 hours ago", now))
        assertEquals(ago(14), PublishedDate.parse("2 weeks ago", now))
    }

    @Test fun `exact dates are read however they are written`() {
        for (text in listOf("January 5, 2026", "5 Jan 2026", "يناير 5, 2026", "5 enero 2026", "2026-01-05", "2026/1/5", "05/01/2026", "2026年1月5日")) assertEquals(text, day("2026-01-05"), PublishedDate.parse(text, now))
    }

    @Test fun `text without a date and future dates are not turned into one`() {
        for (text in listOf("Chapter 12", "الفصل 12", "", "Volume 3 - The May Queen", "2031-01-01")) assertEquals(text, 0L, PublishedDate.parse(text, now))
    }

    @Test fun `labels are read on Madara Themesia and unknown themes`() {
        val madara = """<h1>W</h1><div class="post-content_item"><div class="summary-heading"><h5>الحالة</h5></div><div class="summary-content">مستمرة</div></div>
            <div class="author-content"><a>Oda</a></div><div class="genres-content"><a>أكشن</a>, <a>دراما</a></div>"""
        val themesia = """<h1>W</h1><div class="imptdt">Status <i>Completed</i></div><div class="imptdt">Author <i>Kim</i></div><span class="mgen"><a>Action</a><a>Drama</a></span>"""
        val table = """<h1>W</h1><table><tr><td>Autor:</td><td>Pérez</td></tr><tr><td>Estado</td><td>Finalizado</td></tr></table>"""
        Jsoup.parse(madara).let { assertEquals("Oda", PageMetadata.author(it)); assertEquals(MangaStatus.ONGOING, PageMetadata.status(it)); assertEquals(listOf("أكشن", "دراما"), PageMetadata.genres(it)) }
        Jsoup.parse(themesia).let { assertEquals("Kim", PageMetadata.author(it)); assertEquals(MangaStatus.COMPLETED, PageMetadata.status(it)); assertEquals(2, PageMetadata.genres(it).size) }
        Jsoup.parse(table).let { assertEquals("Pérez", PageMetadata.author(it)); assertEquals(MangaStatus.COMPLETED, PageMetadata.status(it)) }
    }

    @Test fun `placeholders are not presented as information`() {
        val page = Jsoup.parse("""<h1>W</h1><div class="imptdt">Author <i>-</i></div><div class="imptdt">Status <i>Unknown</i></div>""")
        assertEquals("", PageMetadata.author(page)); assertEquals(MangaStatus.UNKNOWN, PageMetadata.status(page))
    }
}

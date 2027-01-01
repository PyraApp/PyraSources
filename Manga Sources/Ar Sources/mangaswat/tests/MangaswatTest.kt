package com.pyramanga.tests.mangaswat

import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.source.PageAccess
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.app.utils.CloudflareChallengeException
import com.pyramanga.sources.mangaswat.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class MangaswatTest {
    private val client = OkHttpClient()

    @Test fun `Swat parses its actual JSON API without fabricated ratings`() {
        val source = MangaSwatSource(client)
        val page = source.parseSeriesPage(fixture("swat-catalog.json"), 1)
        assertEquals("1702854", page.items.single().id)
        assertEquals("Logging Out Is Too Hard", page.items.single().title)
        assertNull(page.items.single().rating)
        assertTrue(page.hasNextPage)
        val content = source.parseChapterContent(fixture("swat-reader.json"), "https://meshmanga.com/chapter/1767847")
        assertEquals(15, content.pages.size)
        assertTrue(content.isComplete)
        assertEquals(0, content.pages.first().index)
    }
}

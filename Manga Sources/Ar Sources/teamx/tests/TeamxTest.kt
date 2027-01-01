package com.pyramanga.tests.teamx

import com.pyramanga.app.domain.model.Page
import com.pyramanga.app.domain.source.PageAccess
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.app.utils.CloudflareChallengeException
import com.pyramanga.sources.teamx.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class TeamxTest {
    private val client = OkHttpClient()

    @Test fun `Team X parses actual latest releases chapters and image elements`() {
        val source = TeamXSource(client)
        val latest = source.parseLatest(Jsoup.parse(fixture("teamx-latest.html"), source.baseUrl), 1)
        // The captured first latest-update box is The Superhuman Era. Murim Psychopath
        // appears earlier in the site's separate navigation links, outside the uta feed.
        assertEquals("the-superhuman-era", latest.items.single().id)
        assertEquals("The Superhuman Era", latest.items.single().title)
        assertTrue(latest.items.single().coverUrl.endsWith("thumbnail_8a287357795c2f399341d7a39ec8ea13.jpg"))
        val chapters = source.parseChapters(Jsoup.parse(fixture("teamx-chapters.html"), source.baseUrl), "murim-psychopath")
        assertEquals(2, chapters.size)
        assertEquals(50f, chapters.first().number, 0f)
        assertFalse(chapters.first().isLocked)
        val content = source.parseChapterContent(Jsoup.parse(fixture("teamx-reader.html"), source.baseUrl), "${source.baseUrl}/series/murim-psychopath/50")
        assertEquals(2, content.pages.size)
        assertTrue(content.pages.all { it.imageUrl.startsWith("https://cdn.olympustaff.com/") })
    }
}

package com.pyramanga.tests.animeonsen

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.sources.animeonsen.Entry
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class AnimeOnsenTest {
    private val requested = mutableListOf<Request>()
    private fun card(key: String, title: String) = """<div class="content" title="$title"><div class="content-image"><img src="https://api.animeonsen.xyz/v4/image/210x300/$key"></div></div>"""
    private val source = Entry().create(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request().also(requested::add)
        val body = if ("/details/" in request.url.encodedPath) """<div class="content-details"><div class="content-image"><img src="https://x/p"></div><div class="content-metadata"><div class="title"><span>Psyren</span><span>PSYЯEN</span></div><div class="score"><span>6.5</span></div><div class="genres"><a href="/genre/Action">Action</a></div><div class="status"><span>Finished Airing</span></div><div class="description"><span>A card.</span></div></div></div><div class="content-languages"><img title="العربية"></div><div class="content-episodes"><a href="https://www.animeonsen.xyz/watch/vfzRdF6BFJ79mCak?episode=1" title="Episode 1: Urban Legend"></a><a href="https://www.animeonsen.xyz/watch/vfzRdF6BFJ79mCak?episode=2" title="Episode 2: Tavoo"></a></div>"""
        else """<div class="content-index">${(1..60).joinToString("") { card("vfzRdF6BFJ79mC%02d".format(it), "Show $it") }}</div>"""
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody("text/html".toMediaType())).build()
    }.build()).single() as AnimeSource

    @Test fun `each page of the list asks the browser for a longer list`() = runBlocking {
        val page = source.browseManga(2, MangaSortOrder.LATEST, null)
        assertEquals("Show 31", page.items.first().title)
        assertEquals(30, page.items.size)
        assertEquals("60", requested.single().tag(Array<String>::class.java)?.get(4))
    }

    @Test fun `details and episodes come from one visit`() = runBlocking {
        val work = source.getMangaDetails("vfzRdF6BFJ79mCak")
        assertEquals("Psyren", work.title)
        assertEquals("A card.\n\nSubtitles: العربية", work.description)
        val episodes = source.getChapterList("vfzRdF6BFJ79mCak")
        assertEquals(listOf("Episode 2: Tavoo", "Episode 1: Urban Legend"), episodes.map { it.title })
        assertEquals(1, requested.size)
        val server = source.getServers(episodes.last().url).single()
        assertEquals(VideoAccess.Page("https://www.animeonsen.xyz/watch/vfzRdF6BFJ79mCak?episode=1"), source.openServer(episodes.last().url, server))
    }
}

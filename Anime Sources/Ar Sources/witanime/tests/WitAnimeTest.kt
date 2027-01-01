package com.pyramanga.tests.witanime

import com.pyramanga.app.domain.source.*
import com.pyramanga.sources.witanime.Entry
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class WitAnimeTest {
    private val requested = mutableListOf<Request>()
    private val source = Entry().create(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request().also(requested::add)
        val body = if (request.url.encodedPath.endsWith("/sources"))
            """{"players":{"HD":[{"token":"b","label":"videa","version":"sub"}],"FHD":[{"token":"a","label":"mega","version":"sub"},{"token":"c","label":"mega","version":"dub"}]},"downloads":{}}"""
        else """<head><meta name="csrf-token" content="T"></head><main></main>"""
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody("text/html".toMediaType())).build()
    }.build()).single() as AnimeSource

    @Test fun `servers arrive with their quality and version, best first`() = runBlocking {
        val servers = source.getServers("one-piece/1180")
        assertEquals(listOf("FHD mega SUB", "FHD mega DUB", "HD videa SUB"), servers.map { "${it.quality} ${it.name} ${it.version}" })
        assertEquals(listOf(1080, 1080, 720), servers.map { it.height })
        assertEquals(listOf("GET /watch/one-piece/1180", "POST /watch/one-piece/1180/sources"), requested.map { "${it.method} ${it.url.encodedPath}" })
        assertEquals("T", requested.last().header("X-CSRF-TOKEN"))
    }

    @Test fun `playback always happens on the site's own page`() = runBlocking {
        val server = source.getServers("movie/akira").first()
        assertTrue(server.opensInBrowser)
        assertEquals(VideoAccess.Page("https://witanime.site/watch/movie/akira"), source.openServer("movie/akira", server))
    }

    @Test fun `series and films keep separate identities`() {
        assertEquals("one-piece", source.workIdOf("https://witanime.site/anime/one-piece"))
        assertEquals("one-piece", source.workIdOf("https://witanime.site/watch/one-piece/1180"))
        assertEquals("movie/akira", source.workIdOf("https://witanime.site/watch/movie/akira"))
    }
}

package com.pyramanga.tests.anime3rb

import com.pyramanga.app.domain.source.*
import com.pyramanga.sources.anime3rb.Entry
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class Anime3rbTest {
    private val requested = mutableListOf<String>()
    private val episode = """<main><div wire:snapshot='{"data":{"video_url":"https:\/\/video.vid3rb.com\/player\/p1?token=t&amp;expires=9"}}'></div>
        <div><label>جودة عالية بحجم أقل [1080p HEVC]</label><a href="https://anime3rb.com/download/h?expires=1&amp;signature=s">تحميل مباشر [302.2 ميغابايت]</a></div>
        <div><label>جودة منخفضة [480p]</label><a href="https://anime3rb.com/download/c?expires=1&amp;signature=s">تحميل مباشر [86.95 ميغابايت]</a></div>
        <div><label>جودة عالية [1080p]</label><a href="https://anime3rb.com/download/a?expires=1&amp;signature=s">تحميل مباشر [1.5 غيغابايت]</a></div></main>"""
    private val player = """var video_sources = [];
        var video_sources = [{"src":"","label":"1080p Premium","res":"10802","premium":true},{"src":"https:\/\/video.vid3rb.com\/video\/a?token=1","label":"1080p","res":"1080","premium":false},
        {"src":"https:\/\/video.vid3rb.com\/video\/c?token=2","label":"480p","res":"480","premium":false}];"""
    private val source = Entry().create(OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url.toString().also(requested::add)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body((if ("/player/" in url) player else episode).toResponseBody("text/html".toMediaType())).build()
    }.build()).single() as AnimeSource

    @Test fun `qualities and sizes are known from the episode page alone`() = runBlocking {
        val servers = source.getServers("https://anime3rb.com/episode/x/1")
        assertEquals(listOf("1080p", "480p", "1080p HEVC"), servers.map { it.quality })
        assertEquals(listOf(1_610_612_736L, 91_173_683L), servers.take(2).map { it.sizeBytes })
        assertEquals(listOf(false, false, true), servers.map { it.opensInBrowser })
        assertEquals(listOf("https://anime3rb.com/episode/x/1"), requested)
    }

    @Test fun `only the chosen quality is opened`() = runBlocking {
        val servers = source.getServers("x/1")
        val opened = source.openServer("x/1", servers[1]) as VideoAccess.Stream
        assertEquals("https://video.vid3rb.com/video/c?token=2", opened.video.url)
        assertTrue(requested.none { "/video/" in it || "/download/" in it })
        assertEquals(VideoAccess.Page("https://anime3rb.com/episode/x/1"), source.openServer("x/1", servers[2]))
    }
}

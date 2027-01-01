package com.pyramanga.tests.animex

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.source.*
import com.pyramanga.sources.animex.Entry
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class AnimeXTest {
    private val requested = mutableListOf<Request>()
    private val source = Entry().create(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request().also(requested::add)
        val body = when (request.url.encodedPath) {
            "/graphql" -> """{"data":{"catalogAnime":{"items":[{"anilistId":154587,"titleRomaji":"Sousou no Frieren","titleEnglish":"Frieren: Beyond Journey’s End","coverImage":{"extraLarge":"https://x/c.jpg"},"status":"FINISHED","averageScore":90,"genres":["Drama"]}],"hasNextPage":false}}}"""
            "/rest/api/episodes" -> """[{"number":1,"titles":{"en":"Urban Legend"},"hasSub":true,"airDateUtc":"2026-10-05T14:00:00Z"},{"number":2,"titles":{},"hasSub":true}]"""
            "/rest/api/servers" -> """{"subProviders":[{"id":"kite"},{"id":"yuki"}],"dubProviders":[]}"""
            else -> "<script>start({animeInfo:{id:\"204011\",anilistId:204011,titleRomaji:\"PSYЯEN\",titleEnglish:\"PSYREN\",titles:{ja:\"サイレン\"},coverImage:{extraLarge:\"https://x/p.jpg\"},description:\"One day.\\u003Cbr>\\u003Cbr>\\nTwo \\\"cards\\\".\",status:\"FINISHED\",genres:[{id:\"0\",name:\"Action\"},{id:\"1\",name:\"Sci-Fi\"}],averageScore:67,slug:\"psy-en-1sjz9\",idMal:63098}})</script>"
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody("text/html".toMediaType())).build()
    }.build()).single() as AnimeSource

    @Test fun `a title is known by the number at the end of its address`() = runBlocking {
        val work = source.searchManga("frieren", 1).items.single()
        assertEquals("154587", work.id)
        assertEquals("https://animex.one/anime/frieren-beyond-journey-s-end-154587", work.url)
        assertEquals("154587", source.workIdOf(work.url))
        assertEquals("204011", source.workIdOf("https://animex.one/watch/psyren-204011-episode-3"))
        assertEquals(9f, work.rating)
    }

    @Test fun `the title page gives the whole story and its genres`() = runBlocking {
        val work = source.getMangaDetails("204011")
        assertEquals("PSYREN", work.title)
        assertEquals("One day.\n\nTwo \"cards\".", work.description)
        assertEquals(listOf("Action", "Sci-Fi"), work.genres)
        assertEquals(MangaStatus.COMPLETED, work.status)
    }

    @Test fun `episodes name their title and open in the site's player`() = runBlocking {
        val episodes = source.getChapterList("204011")
        assertEquals(listOf("Episode 2", "Episode 1: Urban Legend"), episodes.map { it.title })
        val server = source.getServers(episodes.last().url).single()
        assertEquals("id=psy-en-1sjz9&epNum=1", requested.last().url.query)
        assertTrue(server.opensInBrowser)
        assertEquals(VideoAccess.Page("https://plyr.animex.one/e/psy-en-1sjz9/1?lang=sub&autoplay=1"), source.openServer(episodes.last().url, server))
    }
}

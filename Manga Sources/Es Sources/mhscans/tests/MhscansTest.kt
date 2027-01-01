package com.pyramanga.tests.mhscans

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.mhscans.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class MhscansTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun mhScansSkipsTextNovelsWithoutFilteringComicTitles() = runBlocking {
        val source = installedSources(handler {
            """<div class="lib-grid">
               <a href="/comics/text"><img alt="Text"><span> Novel </span></a>
               <a href="/comics/images"><img alt="A Novel Hero"><span>Manhua</span></a></div>"""
        }).single { it.id == "mhscans" }
        assertEquals(listOf("images"), source.searchManga("Novel", 1).items.map { it.id })
    }
    @Test fun mhScansUsesTheWorkTitleWithoutTheSiteSuffix() = runBlocking {
        val source = installedSources(handler {
            """<meta property="og:title" content="Un Guardia - Leer Manhwa en Español | MHScans">
               <div class="comic-hero-v2__titlebar"><h1>Un Guardia</h1></div>"""
        }).single { it.id == "mhscans" }
        assertEquals("Un Guardia", source.getMangaDetails("https://mhscans.com/comics/guardia").title)
    }
}

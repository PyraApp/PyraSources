package com.pyramanga.tests.lectorhub

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.lectorhub.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class LectorhubTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun lectorHubPreservesTheSlotCountForItsLazyPublicReader() = runBlocking {
        val host = "https://lectorhub.j5z.xyz"
        val chapter = "$host/leer/test-comic/capitulo-1"
        val source = installedSources(handler {
            """
                <div id="pagesContainer">
                  <div class="reader-page-shell" data-page="1"><img class="reader-page-image" data-src="/pages/1.jpg"></div>
                  <div class="reader-page-shell" data-page="2"><img class="reader-page-image" data-src=""></div>
                  <div class="reader-page-shell" data-page="3"><img class="reader-page-image"></div>
                </div>
            """.trimIndent()
        }).single { it.id == "lectorhub" }

        val content = source.getChapterContent(chapter)
        assertFalse(content.isComplete)
        assertEquals(listOf("$host/pages/1.jpg"), content.pages.map { it.imageUrl })
        assertEquals(2, content.withheldPageCount)
        assertEquals(chapter, (source as RenderedChapterSource).renderedChapterRequest(chapter)?.url)
    }
    @Test fun lectorHubDocumentTicketsStayInTheOriginatingReader() = runBlocking {
        val source = installedSources(handler {
            """
            <div id="pagesContainer">
                <div class="reader-page-shell" data-page="1"><img class="reader-page-image" src="/api/imagen-capitulo?t=sample"></div>
                <div class="reader-page-shell" data-page="2"><img class="reader-page-image"></div>
            </div>
            """
        }).single { it.id == "lectorhub" }
        val content = source.getChapterContent("https://lectorhub.j5z.xyz/leer/alpha/capitulo-1")
        assertTrue(content.pages.isEmpty())
        assertEquals(2, content.withheldPageCount)
    }
}

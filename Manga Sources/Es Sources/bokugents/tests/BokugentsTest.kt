package com.pyramanga.tests.bokugents

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.bokugents.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class BokugentsTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun browserCatalogueKeepsChapterImagesInTheDocumentAndPreservesTheirCount() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("catalogue", request.tag(Array<String>::class.java)?.first())
            val body = """<main data-pyra-catalogue><div id="readerarea">
                <img src="https://images.test/1.jpg"><img src="https://images.test/2.jpg">
            </div></main>"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val source = installedSources(client).single { it.id == "bokugents" }
        val content = source.getChapterContent("https://bokugents.com/alpha-1/")
        assertEquals(2, content.withheldPageCount)
        assertTrue(content.pages.isEmpty())
    }
}

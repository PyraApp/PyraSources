package com.pyramanga.tests.violetmanga

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.violetmanga.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class VioletmangaTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun themesiaReadsTheFullPublicManifestWhenHtmlOnlyMountsTheFirstPage() = runBlocking {
        val host = "https://violetmanga.com"
        val source = installedSources(handler {
            """
                <div id="readerarea"><img src="$host/pages/1.jpg"></div>
                <script>ts_reader.run({"is_novel":false,"protected":false,
                    "sources":[{"images":["$host/pages/1.jpg","$host/pages/2.jpg","$host/pages/3.jpg"]}]});</script>
            """.trimIndent()
        }).single { it.id == "violetmanga" }

        val content = source.getChapterContent("$host/test-comic-chapter-1/")
        assertTrue(content.isComplete)
        assertEquals(listOf(0, 1, 2), content.pages.map { it.index })
        assertEquals((1..3).map { "$host/pages/$it.jpg" }, content.pages.map { it.imageUrl })
    }
    @Test fun violetSearchMatchesPunctuationInTheDisplayedTitleAndRecognizesAnEmptyPage() = runBlocking {
        val terms = mutableListOf<String>()
        val backend = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val term = requireNotNull(request.url.queryParameter("s"))
            terms.add(term)
            val html = if (term == "missing") "<div class='listupd'>Not Found</div>" else
                """<div class="listupd"><div class="bsx"><a title="The Time-limited Extra" href="/comics/extra/"></a></div></div>"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(html.toResponseBody()).build()
        }.build()
        val source = installedSources(backend).single { it.id == "violetmanga" }
        assertEquals("extra", source.searchManga("The Time-limited  Extra — Villain’s House", 1).items.single().id)
        assertTrue(source.searchManga("missing", 1).items.isEmpty())
        assertTrue(source.searchManga("—", 1).items.isEmpty())
        assertEquals(listOf("The Time limited Extra Villain s House", "missing"), terms)
    }
}

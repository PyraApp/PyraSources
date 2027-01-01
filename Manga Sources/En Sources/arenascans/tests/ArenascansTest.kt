package com.pyramanga.tests.arenascans

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.arenascans.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class ArenascansTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun arenaFindsWorksInTheNewListAndResolvesReaderImages() = runBlocking {
        val source = installedSources(handler {
            """
            <div class="mrc-title"><a href="/manga/alpha/" title="Alpha"><img src="/alpha.jpg">Alpha</a></div>
            <div id="chapterlist"><ul><li><a href="/alpha-chapter-1/">Chapter 1</a></li></ul></div>
            <div id="readerarea"><img src="/one.jpg"><img src="/two.jpg"></div>
            """
        }).single { it.id == "arenascans" }
        val work = source.searchManga("Alpha", 1).items.single()
        val chapter = source.getChapterList(work.url).single()
        assertEquals(2, source.getChapterContent(chapter.url).pages.size)
    }
}

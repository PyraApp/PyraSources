package com.pyramanga.tests.kuaikan

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.kuaikan.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class KuaikanTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun mobileKuaikanReadsTopicAndReaderWithoutEvaluatingScript() = runBlocking {
        val catalog = installedSources(handler {
            """<script>window.__NUXT__=(function(a){return {data:[{topicInfo:{id:a,title:"Example"},
                comicList:[{id:1,title:"One",can_view:true},{id:2,title:"Two",can_view:false}]}]}}(12))</script>"""
        }).single { it.id == "kuaikan" }
        assertEquals("Example", catalog.getMangaDetails("12").title)
        assertEquals(listOf(true, false), catalog.getChapterList("12").map { it.isLocked })
        val reader = installedSources(handler {
            """<script>window.__NUXT__=(function(a){return {data:[{id:a,comicInfo:{id:a,locked:false}}]}}(1))</script>
               <img class="imgag" data-src="https://example.test/1.jpg"><img class="imgag"><img src="/ad">"""
        }).single { it.id == "kuaikan" }
        val content = reader.getChapterContent("1")
        assertEquals("https://example.test/1.jpg", content.pages.single().imageUrl)
        assertEquals(1, content.withheldPageCount)
    }
}

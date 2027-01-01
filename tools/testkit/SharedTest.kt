package com.pyramanga.tests

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class SharedTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun theImageCatalogueSkipsWorksWithPublishersNovelLabels() = runBlocking {
        val backend = handler { host ->
            when (host) {
                "violetmanga.com" -> """
                    <div class="bsx"><a href="/comics/novel/" title="Novel"><span class="novelabel">Novel</span></a></div>
                    <div class="bsx"><a href="/comics/illustrated/" title="Illustrated"></a></div>
                """
                "api.azorafly.com" -> """{"posts":[{"slug":"novel","postTitle":"Novel","isNovel":true},
                    {"slug":"illustrated","postTitle":"Illustrated","isNovel":false}],"totalCount":2}"""
                else -> error(host)
            }
        }
        val sources = installedSources(backend).filter { it.id in listOf("violetmanga", "azorafly") }
        for (source in sources) {
            assertEquals(listOf("illustrated"), source.browseManga(1, source.capabilities.defaultSortOrder).items.map { it.id })
        }
    }

    @Test fun apiCatalogueReadsEveryChapterPageLocksAndPublicTimers() = runBlocking {
        val requests = mutableListOf<String>()
        val backend = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            requests += url.toString()
            val skip = url.queryParameter("skip")?.toInt() ?: 0
            val body = when {
                url.encodedPath.endsWith("/post") -> """{"post":{"id":7,"slug":"work","postTitle":"Work","isNovel":false}}"""
                else -> {
                    val rows = (skip until minOf(skip + 2, 3)).joinToString(",") { index -> val number = 3 - index
                        """{"slug":"chapter-$number","number":$number,"title":null,"createdAt":"2026-12-0${number}T00:00:00Z","isAccessible":${number < 2},
                            "isLocked":${number > 1},"isPermanentlyLocked":${number == 3},"unlockAt":"2030-01-01T00:00:00Z"}""" }
                    """{"post":{"chapters":[$rows]},"totalChapterCount":3}"""
                }
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val chapters = installedSources(backend).single { it.id == "azorafly" }.getChapterList("https://azorafly.com/series/work")
        assertEquals(listOf(3f, 2f, 1f), chapters.map { it.number })
        assertEquals(listOf(true, true, false), chapters.map { it.isLocked })
        // A permanent lock has no countdown even if the API fills its date.
        assertEquals(listOf(true, false, true), chapters.map { it.unlockAtMillis == null })
        assertEquals("https://azorafly.com/series/work/chapter-2", chapters[1].id)
        assertEquals("", chapters[0].title)
    }
}

package com.pyramanga.tests.lavascans

import com.pyramanga.app.domain.source.RenderedChapterSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.lavascans.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class LavascansTest {
    private val client = OkHttpClient()






























    private fun handler(body: (host: String) -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.host).toResponseBody()).build()
        }.build()

    @Test fun timedHtmlChaptersKeepTheirDeadlineOnTheCorrectRow() = runBlocking {
        val backend = OkHttpClient.Builder().addInterceptor { chain ->
            val body = """
                <div class="ch-item locked">
                  <a class="ch-main-anchor" href="/sample-chapter-2/"><span class="chapternum">فصل 2</span></a>
                  <time data-unlock datetime="2090-01-01T00:00:00Z"></time>
                </div>
                <div class="ch-item premium" data-purchased="true" data-free-at="3786912000"><a class="ch-main-anchor" href="/sample-chapter-1/">فصل 1</a></div>
            """.trimIndent()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val source = installedSources(backend).single { it.id == "lavascans" }
        val chapters = source.getChapterList("https://lavascans.com/manga/sample/")
        assertEquals(listOf(true, false), chapters.map { it.isLocked })
        assertEquals(listOf(java.time.Instant.parse("2090-01-01T00:00:00Z").toEpochMilli(), null),
            chapters.map { it.unlockAtMillis })
    }
    @Test fun lavaScansReadsAndReusesUnlockTimesFromPublicLockedChapterPages() = runBlocking {
        val work = "/manga/sample/"
        val timed = "/sample-chapter-3/"
        val locked = "/sample-chapter-2/"
        val free = "/sample-chapter-1/"
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val backend = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            requested += path
            val body = when (path) {
                work -> """
                    <div class="ch-item locked"><a class="ch-main-anchor" href="$timed">الفصل 3</a></div>
                    <div class="ch-item locked"><a class="ch-main-anchor" href="$locked">الفصل 2</a></div>
                    <div class="ch-item"><a class="ch-main-anchor" href="$free">الفصل 1</a></div>
                """
                timed -> """
                    <div class="lock-card"><div class="countdown-container"><span id="countdown-timer"></span></div></div>
                    <script>
                        const releaseTime = 3786912000000;
                        function updateCountdown() {
                            document.getElementById('countdown-timer').textContent = releaseTime - Date.now();
                        }
                    </script>
                """
                locked -> """<div class="lock-card"><div class="lock-status">Locked</div></div>"""
                else -> error("Unexpected chapter request $path")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val source = installedSources(backend).single { it.id == "lavascans" }
        val chapters = source.getChapterList("https://lavascans.com$work")
        assertEquals(listOf(true, true, false), chapters.map { it.isLocked })
        assertEquals(listOf(3_786_912_000_000L, null, null), chapters.map { it.unlockAtMillis })
        assertEquals(chapters, source.getChapterList("https://lavascans.com$work"))
        assertEquals(mapOf(timed to 1, locked to 1), requested.filterNot { it == work }.groupingBy { it }.eachCount())
    }
}

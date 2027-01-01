package com.pyramanga.tests.mangabats

import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.mangabats.*
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class MangabatsTest {
    private val base = "https://www.mangabats.com"
    private val work = "$base/manga/hirayasumi"

    private fun source(body: (Request) -> String) = installedSources(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request).toResponseBody()).build()
        }.build()
    ).single { it.id == "mangabats" }




    private fun batch(offset: Int, more: Boolean, vararg numbers: Int): String {
        val rows = numbers.joinToString(",") { number ->
            """{"chapter_slug":"chapter-$number","chapter_name":"Chapter $number","chapter_num":$number}"""
        }
        return """{"success":true,"data":{"chapters":[$rows],
            "pagination":{"offset":$offset,"limit":2,"total":3,"has_more":$more}}}"""
    }

    @Test fun catalogueFollowsNumberedLinksAndStopsBeforeTheLastPageShortcut() = runBlocking {
        val source = source { request ->
            val page = request.url.queryParameter("page")
            val next = if (page == "1") """<a href="?page=2">2</a>""" else ""
            """<div class="list-comic-item-wrap">
                <a class="list-story-item bookmark_check cover" href="/manga/title-$page" title="Title $page">
                    <img data-src="https://img-r1.2xstorage.com/thumb/title-$page.webp">
                </a></div>
                <div class="group_page"><a class="page_select">$page</a>$next
                    <a class="page_blue page_last" href="?page=2">Last(2)</a></div>"""
        }
        val first = source.browseManga(1, MangaSortOrder.LATEST)
        val second = source.browseManga(2, MangaSortOrder.LATEST)
        assertTrue(first.hasNextPage)
        assertFalse(second.hasNextPage)
        assertEquals("title-1", first.items.single().id)
        assertEquals("title-2", second.items.single().id)
    }
    @Test fun followsChapterOffsetsAndSendsOnlyTheOriginToImageServers() = runBlocking {
        val source = source { request ->
            when (request.url.encodedPath) {
                "/api/manga/hirayasumi/chapters" -> {
                    check(request.header("Referer") == work)
                    when (request.url.queryParameter("offset")) {
                        "0" -> batch(0, true, 2, 1)
                        "2" -> batch(2, false, 0)
                        else -> error("Invalid chapter offset")
                    }
                }
                "/manga/hirayasumi/chapter-0" -> """<div class="container-chapter-reader">
                    <img src="https://imgs-2.2xstorage.com/hirayasumi/0/0.webp">
                    <img src="https://imgs-2.2xstorage.com/hirayasumi/0/1.webp"></div>"""
                else -> error("Unexpected request")
            }
        }
        val chapters = source.getChapterList(work)
        assertEquals(listOf("chapter-2", "chapter-1", "chapter-0"), chapters.map { it.id })
        assertEquals(listOf(0, 1, 2), chapters.map { it.sourceOrder })
        assertTrue(chapters.all { it.mangaId == "hirayasumi" && it.sourceId == "mangabats" })
        val content = source.getChapterContent(chapters.last().url)
        assertEquals(listOf(0, 1), content.pages.map { it.index })
        assertTrue(content.pages.all { it.headers["Referer"] == "$base/" })
    }
    @Test fun rejectsRepeatedOrTruncatedChapterBatches() {
        for (batch in listOf(batch(0, true, 2, 1), batch(0, false, 2, 1))) {
            val source = source { batch }
            val failure = assertThrows(SourceException::class.java) { runBlocking { source.getChapterList(work) } }
            assertEquals(SourceErrorKind.STRUCTURE_CHANGED, failure.kind)
        }
    }
}

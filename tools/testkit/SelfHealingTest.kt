package com.pyramanga.tests

import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.SelfHealingSource
import com.pyramanga.testkit.*
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

/** A redesign renames every class, id and data attribute. Links, artwork and text survive it. */
class SelfHealingTest {
    private fun client(body: String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
    }.build()
    private fun source(id: String, body: String): MangaSource = installedSources(client(body)).single { it.id == id }

    private fun catalogue(id: String, page: String, order: MangaSortOrder = MangaSortOrder.LATEST) = runBlocking {
        val before = source(id, page).browseManga(1, order).items
        val changed = source(id, redesign(page))
        val failure = assertThrows(SourceException::class.java) { runBlocking { changed.browseManga(1, order) } }
        assertEquals("$id must notice the redesign", SourceErrorKind.STRUCTURE_CHANGED, failure.kind)
        before to SelfHealingSource.wrap(changed).browseManga(1, order).items
    }

    private val cards = (1..12).joinToString("") { n -> """<div class="bsx"><a href="https://athreascans.com/manga/work-$n/" title="Work Number $n">
        <div class="limit"><img src="https://athreascans.com/covers/$n.webp" alt=""></div><div class="tt">Work Number $n</div></a>
        <a class="epxs" href="https://athreascans.com/work-$n-chapter-${n * 3}/">Chapter ${n * 3}</a></div>""" }
    private val shell = { body: String -> """<html><head><title>x</title></head><body><header class="menu"><a href="/manga/">All</a><a href="/bookmark/">Saved</a>
        <img class="logo" src="https://athreascans.com/logo.png"></header>$body<div class="hpage"><a class="r" href="?page=2">Next</a></div>
        <footer><a href="/privacy-policy/">Privacy</a><a href="/contact/">Contact</a></footer></body></html>""" }

    @Test fun `catalogue survives a redesign with the same works covers and identities`() {
        val (before, after) = catalogue("athreascans", shell(cards))
        assertEquals(12, before.size)
        assertEquals(before.map { it.id }, after.map { it.id })
        assertEquals(before.map { it.coverUrl }, after.map { it.coverUrl })
        assertEquals("Work Number 1", after.first().title)
    }

    @Test fun `chapter list keeps order numbers and locks after a redesign`() = runBlocking {
        val rows = (30 downTo 1).joinToString("") { n -> """<li data-num="$n"${if (n == 30) " class=\"locked\"" else ""}><div class="eph-num">
            <a href="https://athreascans.com/work-1-chapter-$n/"><span class="chapternum">Chapter $n</span></a></div></li>""" }
        val page = shell("""<h1 class="entry-title">Work Number 1</h1><div id="chapterlist"><ul>$rows</ul></div>""")
        val url = "https://athreascans.com/manga/work-1/"
        val before = source("athreascans", page).getChapterList(url)
        // This parser returns no rows after a redesign. The empty list must be repaired as well.
        val after = SelfHealingSource.wrap(source("athreascans", redesign(page))).getChapterList(url)
        assertEquals(30, before.size)
        assertEquals(before.map { it.number }, after.map { it.number })
        assertEquals(before.map { it.id }, after.map { it.id })
    }

    @Test fun `reader pages keep their order after a redesign and never include the logo`() = runBlocking {
        val page = shell("<div id=\"readerarea\">" + (1..20).joinToString("") { "<p><img src=\"https://cdn.athreascans.com/w1/c1/%02d.webp\"></p>".format(it) } + "</div>")
        val url = "https://athreascans.com/work-1-chapter-1/"
        val before = source("athreascans", page).getChapterContent(url)
        val after = (SelfHealingSource.wrap(source("athreascans", redesign(page))) as SelfHealingSource).recoverPages(url)
        assertEquals(20, before.pages.size)
        assertEquals(before.pages.map { it.imageUrl }, after.pages.map { it.imageUrl })
    }

    @Test fun `a maintenance page is never presented as content`() {
        for (id in listOf("athreascans", "teamx", "mangatek")) {
            val body = "<html><body><h1>Maintenance</h1><p>We will be back soon</p><a href='/discord'>Discord</a></body></html>"
            val failure = assertThrows(SourceException::class.java) {
                runBlocking { SelfHealingSource.wrap(source(id, body)).browseManga(1, MangaSortOrder.LATEST) }
            }
            assertEquals(SourceErrorKind.STRUCTURE_CHANGED, failure.kind)
        }
    }
}

package com.pyramanga.tests.mangatek

import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import com.pyramanga.app.domain.source.kit.*
import com.pyramanga.sources.mangatek.*
import com.pyramanga.testkit.*
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.Assert.*
import org.junit.Test

class MangatekTest {
    private val source = MangaTekSource(OkHttpClient())
    private val url = "${source.baseUrl}/reader/judgment/18"
    private val selector = requireNotNull(source.renderedChapterRequest(url)).imageSelector

    // Public reader structure with a cover, a dialogue page and a silent page.
    private fun reader(mode: String, spaced: Boolean): Document {
        val props = """{"textMode": [0, "$mode"], "imageUrls": [1, [[0, "https://img.mangatek.com/a.webp"],
            [0, "https://img.mangatek.com/b.webp"], [0, {"pending": [0, true]}]]], "error": [0, null]}"""
        return Jsoup.parse("""
            <astro-island component-url="/_astro/ChapterImageViewer.js">
                <div class="manga-page" data-page="1"><img data-url="https://img.mangatek.com/a.webp"></div>
                <div class="manga-page" data-page="2"><img data-url="https://img.mangatek.com/b.webp"></div>
                <div class="manga-page" data-page="3"><img data-src=""></div>
            </astro-island>
            <div class="manga-page"><canvas></canvas></div>
        """, url).also {
            it.selectFirst("astro-island")!!.attr("props", if (spaced) props else props.replace(" ", ""))
        }
    }

    @Test fun machineTranslationWaitsForItsOwnLayersAndKeepsEveryRowInOrder() {
        for (spaced in listOf(false, true)) {
            val document = reader("overlay", spaced)
            val content = source.parseChapterContent(document, url)
            assertEquals(3, content.withheldPageCount)
            assertTrue(content.pages.isEmpty())
            assertTrue(document.select(selector).isEmpty())
            document.selectFirst("[data-page=2]")!!.append("<canvas class='overlay-canvas'></canvas>")
            assertEquals(listOf("1", "2", "3"), document.select(selector).eachAttr("data-page"))
        }
    }
    @Test fun separateHtmlAndSvgDialogueAreLayersButControlsAndTranscriptsAreNot() {
        assertTrue(selector.length <= 512)
        for (layer in listOf(
            "<span style='position:absolute;top:10%'>مرحبا</span>",
            "<div style='position:absolute;font-size:18px'>مرحبا</div>",
            "<svg><text>مرحبا</text></svg>",
            "<div class='text-layer'><span>مرحبا</span></div>"
        )) {
            val doc = reader("overlay", false)
            doc.body().append("<section><span dir=rtl>Transcript</span></section>")
            doc.selectFirst("[data-page=1]")!!.append("<div class=skeleton></div><button>Retry</button>")
            assertTrue(doc.select(selector).isEmpty())
            doc.selectFirst("[data-page=2]")!!.append(layer)
            assertEquals(listOf("1", "2", "3"), doc.select(selector).eachAttr("data-page"))
            assertTrue(source.parseChapterContent(doc, url).pages.isEmpty())
        }
    }
    @Test fun pretranslatedPagesUseImagesWhileThePublisherFillsPendingRows() {
        for (spaced in listOf(false, true)) {
            val document = reader("baked", spaced)
            val content = source.parseChapterContent(document, url)
            assertEquals(2, content.pages.size)
            assertEquals(1, content.withheldPageCount)
            document.selectFirst("[data-page=2] img")!!.remove()
            assertEquals(listOf("1", "2", "3"), document.select(selector).eachAttr("data-page"))
            val island = document.selectFirst("astro-island")!!
            island.attr("props", island.attr("props").replace("https://img.mangatek.com/b.webp", ""))
            val sparse = source.parseChapterContent(document, url)
            assertEquals(listOf(0), sparse.pages.map { it.index })
            assertEquals(2, sparse.withheldPageCount)
        }
    }
    @Test fun refusalWithoutAPageListDoesNotTriggerRendering() {
        val document = reader("overlay", false)
        document.selectFirst("astro-island")!!.attr("props", """{"error":[0,"Locked"]}""")
        val failure = assertThrows(SourceException::class.java) { source.parseChapterContent(document, url) }
        assertEquals(SourceErrorKind.LOCKED, failure.kind)
    }
    @Test fun publisherDenialTakesPrecedenceOverAnOverlayPreview() {
        val document = reader("overlay", false)
        val island = document.selectFirst("astro-island")!!
        island.attr("props", island.attr("props").replace("null", "\"Locked\""))
        val failure = assertThrows(SourceException::class.java) { source.parseChapterContent(document, url) }
        assertEquals(SourceErrorKind.LOCKED, failure.kind)
    }
    @Test fun formatAndGenresAreIndependentAndEncodedOnce() {
        org.junit.Assert.assertEquals("&type=comic&genres=action%2Cdrama", source.filterQuery("@format:comic|action|drama"))
        org.junit.Assert.assertEquals("&genres=action", source.filterQuery("action"))
        org.junit.Assert.assertEquals("&type=manhua", source.filterQuery("@format:manhua"))
        org.junit.Assert.assertEquals("", source.filterQuery(null))
        val doc = org.jsoup.Jsoup.parse("""<a class="manga-card" href="/manga/sample"><span>مانهوا</span>
            <h3>Example</h3><div><span>فانتازيا</span><span>أكشن</span></div></a>""")
        val work = source.parseMangaList(doc, 1).items.single()
        org.junit.Assert.assertEquals("manhwa", work.type)
        org.junit.Assert.assertEquals(listOf("فانتازيا", "أكشن"), work.genres)
    }
}

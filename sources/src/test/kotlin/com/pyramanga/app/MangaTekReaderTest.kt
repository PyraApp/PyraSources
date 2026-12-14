package com.pyramanga.app

import com.pyramanga.app.data.remote.sources.MangaTekSource
import com.pyramanga.app.domain.source.SourceErrorKind
import com.pyramanga.app.domain.source.SourceException
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.Assert.*
import org.junit.Test

class MangaTekReaderTest {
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

    @Test fun pretranslatedPagesUseImagesWhileThePublisherFillsPendingRows() {
        for (spaced in listOf(false, true)) {
            val document = reader("baked", spaced)
            val content = source.parseChapterContent(document, url)
            assertEquals(2, content.pages.size)
            assertEquals(1, content.withheldPageCount)
            assertEquals(listOf("img", "img", "img"), document.select(selector).map { it.tagName() })
        }
    }

    @Test fun publisherDenialTakesPrecedenceOverAnOverlayPreview() {
        val document = reader("overlay", false)
        val island = document.selectFirst("astro-island")!!
        island.attr("props", island.attr("props").replace("null", "\"Locked\""))
        val failure = assertThrows(SourceException::class.java) { source.parseChapterContent(document, url) }
        assertEquals(SourceErrorKind.LOCKED, failure.kind)
    }
}

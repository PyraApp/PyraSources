package com.pyramanga.sources.mangarawjp

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient

private val site = HtmlCatalogue(
    id = "mangarawjp", name = "MangaRawJP", url = "https://mangarawjp.net", language = "ja", workPath = "manga",
    browse = { page, sort -> "/list-manga/$page?order_by=${if (sort == POPULAR) "views" else "lastest"}" },
    search = { page, query -> "/list-manga/$page?order_by=lastest&search=$query" },
    cards = ".original .unit", chapters = ".m-list li.item a[href], a[href*='/read/']:has(.chapter-number)",
    chapterTitle = "span", pages = ".ImageGallery img[data-original]",
    sorts = listOf(LATEST, POPULAR), title = ".manga-detail h1, h1",
    cover = ".manga-detail .poster img", synopsis = ".manga-detail .description"
)

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(HtmlCatalogueSource(client, site))
}

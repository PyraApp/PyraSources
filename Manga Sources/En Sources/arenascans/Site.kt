package com.pyramanga.sources.arenascans

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient

private val site = HtmlCatalogue(
    "arenascans", "Arena Scans", "https://arenascan.com", "en", "manga",
    browse = { page, sort -> "/manga/?order=${if (sort == POPULAR) "popular" else "update"}&page=$page" },
    search = { page, query -> "/manga/?q=$query&page=$page" },
    cards = ".mrc-title, .bsx", chapters = "#chapterlist li a[href]",
    pages = "#readerarea img:not([src*=logo])", sorts = listOf(LATEST, POPULAR),
    cover = ".mrc-series__cover img, .thumb img", synopsis = ".mrc-synopsis, .entry-content[itemprop=description]",
    readerDom = "#readerarea img:not([src*=logo])", readerState = true, hasLockedChapters = true
)

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(HtmlCatalogueSource(client, site))
}

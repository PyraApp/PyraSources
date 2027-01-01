package com.pyramanga.sources.mhscans

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient

private val site = HtmlCatalogue(
    id = "mhscans", name = "MHScans", url = "https://mhscans.com", language = "es", workPath = "comics",
    browse = { page, sort -> "/library?page=$page&sort=${if (sort == POPULAR) "views" else "updated"}" },
    search = { page, query -> "/library?page=$page&q=$query" }, cards = ".lib-grid > a[href^='/comics/']",
    chapters = "a[href^='/leer/'][data-chapter-num]", chapterTitle = "[data-cl-title]",
    pages = "img.page-img", sorts = listOf(LATEST, POPULAR),
    novelLabel = """span:matchesOwn((?i)^\s*novel(?:a)?\s*$)""",
    title = ".comic-hero-v2__titlebar h1, .comic-hero h1", cover = ".comic-hero__cover img, .comic-hero-v2__cover img", synopsis = "#comic-description",
    next = "nav.lib-pagination a[aria-label=Siguiente]", hasLockedChapters = true,
    chapterDocument = { url, page -> "$url/chapters?page=$page" },
    chapterPageCountHeader = "X-Pages"
)

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(HtmlCatalogueSource(client, site))
}

package com.pyramanga.sources.weloma

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient

private val site = HtmlCatalogue(
    id = "weloma", name = "WeLoMa", url = "https://weloma.net", language = "ja", workPath = "m",
    browse = { page, sort -> "/manga-list.html?page=$page&sort=${if (sort == POPULAR) "views" else "last_update"}" },
    search = { page, query -> "/manga-list.html?page=$page&name=$query" },
    cards = ".thumb-item-flow:has(.series-title a[href^='/m/'])", sorts = listOf(LATEST, POPULAR),
    chapters = ".at-series a[href^='/c/']", chapterTitle = ".chapter-title, b, strong",
    pages = "#chapter-images img[data-img]", title = "h3[data-enc], h1",
    cover = ".series img, .cover img", synopsis = ".summary", next = ".pagination a:matchesOwn(»|Next|›), .pagination li.active + li a, a[rel=next]", encodedTitle = true, encodedImages = true
)

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(HtmlCatalogueSource(client, site))
}

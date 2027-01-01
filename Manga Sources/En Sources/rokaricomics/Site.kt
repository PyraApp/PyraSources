package com.pyramanga.sources.rokaricomics

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient

private val site = themesia("rokaricomics", "Rokari Comics", "https://rokaricomics.com", "en",
    chapterLinks = "#chapterlist li, .eplister li, .bxcl li",
    chapterLock = ".locked, .premium, [data-locked=true], .chbox > .text-gold")

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(HtmlCatalogueSource(client, site))
}

package com.pyramanga.sources.mangalik

import com.pyramanga.app.domain.model.*
import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR
import com.pyramanga.app.domain.source.*
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient

private val site = madara("mangalik", "MangaLik", "https://mangaleknet.com", "ar", previousHost = "mangalik.net", latestOnHome = true)

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(HtmlCatalogueSource(client, site))
}

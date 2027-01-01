package com.pyramanga.sources.vortexscans

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(IkenSource(client, "vortexscans", "Vortex Scans", "https://vortexscans.org", "en"))
}

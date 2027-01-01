package com.pyramanga.sources.hivetoons

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import com.pyramanga.app.domain.source.kit.*
import okhttp3.OkHttpClient

/** Pyra opens this source through [Entry]. */
class Entry : PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(IkenSource(client, "hivetoons", "HiveToons", "https://hivetoons.org", "en"))
}

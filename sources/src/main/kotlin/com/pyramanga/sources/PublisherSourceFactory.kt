package com.pyramanga.sources

import com.pyramanga.app.data.remote.sources.MangaSwatSource
import com.pyramanga.app.data.remote.sources.MangaTekSource
import com.pyramanga.app.data.remote.sources.TeamXSource
import com.pyramanga.app.data.remote.sources.AsuraScansSource
import com.pyramanga.app.data.remote.sources.AsmoToonSource
import com.pyramanga.app.data.remote.sources.RawkumaSource
import com.pyramanga.app.data.remote.sources.DilarSource
import com.pyramanga.app.data.remote.sources.ProComicSource
import com.pyramanga.app.data.remote.sources.CookmanaSource
import com.pyramanga.app.data.remote.sources.DogeMangaSource
import com.pyramanga.app.data.remote.sources.KuaikanSource
import com.pyramanga.app.data.remote.sources.MangaDexSource
import com.pyramanga.app.data.remote.sources.publishedHtmlCatalogues
import com.pyramanga.app.domain.source.MangaSource
import okhttp3.OkHttpClient

/** Source order and identities are publisher-controlled, without rebuilding the application. */
class PublisherSourceFactory : com.pyramanga.app.domain.source.PublisherSourceFactory {
    override fun create(client: OkHttpClient): List<MangaSource> = listOf(
        MangaTekSource(client), MangaSwatSource(client), TeamXSource(client), AsuraScansSource(client), RawkumaSource(client), DilarSource(client),
        ProComicSource(client, "ar"), ProComicSource(client, "en"),
        CookmanaSource(client), DogeMangaSource(client), KuaikanSource(client), AsmoToonSource(client)
    ) + publishedHtmlCatalogues(client) +
        listOf("ar", "en", "es").map { MangaDexSource(client, it) }
}

package com.pyramanga.app

import com.pyramanga.app.domain.source.PublisherSourceFactory
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class PublisherFactoryTest {
    @Test fun factoryImplementsHostApiAndPreservesIndependentSourceIdentities() {
        val factory = Class.forName("com.pyramanga.sources.PublisherSourceFactory").getDeclaredConstructor().newInstance()
        assertTrue(factory is PublisherSourceFactory)
        val sources = (factory as PublisherSourceFactory).create(OkHttpClient())
        assertEquals(listOf("mangatek", "mangaswat", "teamx", "asurascans", "rawkuma"), sources.take(5).map { it.id })
        assertEquals(listOf("MangaTek", "Swat Manga", "Team X", "Asura Scans", "Rawkuma"), sources.take(5).map { it.name })
        assertEquals(sources.size, sources.map { it.toDescriptor() }.distinctBy { it.id }.size)
        assertEquals(listOf("en"), sources.first { it.id == "asurascans" }.lang)
        assertEquals(listOf("ja"), sources.first { it.id == "rawkuma" }.lang)
        assertTrue(sources.all { it.baseUrl.startsWith("https://") })
        val mangaDex = sources.filter { it.name == "MangaDex" }
        assertEquals(listOf("ar", "en", "es"), mangaDex.map { it.lang.single() })
        assertEquals(listOf("mangadex-ar", "mangadex-en", "mangadex-es"), mangaDex.map { it.id })
        val englishCatalogues = sources.filter { it.id in setOf("en-thunderscans", "kingodshojo", "rokaricomics") }
        assertEquals(
            listOf("https://en-thunderscans.com", "https://kingofshojo.com", "https://rokaricomics.com"),
            englishCatalogues.map { it.baseUrl }
        )
        assertTrue(englishCatalogues.all { it.lang == listOf("en") })
    }
}

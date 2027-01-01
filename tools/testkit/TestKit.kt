package com.pyramanga.testkit

import com.pyramanga.app.domain.source.MangaSource
import com.pyramanga.app.domain.source.PublisherSourceFactory
import okhttp3.OkHttpClient
import org.jsoup.Jsoup

/** Captured responses live beside the source that reads them. */
fun fixture(name: String): String = checkNotNull(Thread.currentThread().contextClassLoader.getResourceAsStream(name)) { name }
    .bufferedReader(Charsets.UTF_8).use { it.readText() }

/** Every source folder, opened exactly as the app opens an installed package. */
fun installedSources(client: OkHttpClient): List<MangaSource> = fixture("entries.txt").lines().filter(String::isNotBlank)
    .flatMap { (Class.forName(it).getDeclaredConstructor().newInstance() as PublisherSourceFactory).create(client) }

/** Renames every class, id and data attribute, as a site redesign does. Links, artwork and text survive it. */
fun redesign(html: String): String = Jsoup.parse(html).apply {
    select("*").forEach { element ->
        if (element.className().isNotBlank()) element.attr("class", "x" + Integer.toHexString(element.className().hashCode()))
        element.removeAttr("id"); element.removeAttr("itemprop")
        element.attributes().filter { it.key.startsWith("data-") && it.key !in setOf("data-src", "data-original", "data-lazy-src") }
            .map { it.key }.forEach(element::removeAttr)
    }
    select("astro-island").forEach { it.removeAttr("component-url"); it.removeAttr("props") }
}.outerHtml()

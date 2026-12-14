package com.pyramanga.tools

import com.pyramanga.app.domain.source.PublisherSourceFactory
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import java.io.File

private val siteLogoPaths = mapOf(
    "mangatek" to "/Logo/logo-192x192.png",
    "asurascans" to "/icons/apple-touch-icon.png",
    "dilar" to "/logo192.png",
    "dogemanga" to "/logo-144x144.png",
    "lavascans" to "/wp-content/uploads/2024/09/2024-09-28-10-58-25-1727564305679-180x180.png",
    "athreascans" to "/wp-content/uploads/ath-pwa/athreascans-192.png",
    "arenascans" to "/wp-content/uploads/2024/05/37353d5b-214e-4d1d-acef-265067ef0c8e_c03f4d14-ddbc-48ff-b7cb-b19366af81b4.png",
    "violetmanga" to "/wp-content/uploads/2024/11/2024-11-03-07-40-40-1730662840074-180x180.png",
    "en-thunderscans" to "/wp-content/uploads/2023/12/cropped-EN-TH-WEB-180x180.png",
    "rokaricomics" to "/wp-content/uploads/2025/06/cropped-Untitled_Artwork-2-180x180.png",
    "3asq" to "/wp-content/uploads/2021/06/cropped-ICON-180x180.png",
    "hizomanga" to "/wp-content/uploads/2021/04/cropped-logo_free-file-180x180.png",
    "azorafly" to "/apple-touch-icon.png",
    "hivetoons" to "/apple-touch-icon.png",
    "kuramanga" to "/apple-touch-icon.png",
    "lectorhub" to "/assets/favicons/apple-touch-icon.png",
    "mhscans" to "/uploads/icons/apple-touch-icon.png?v=1794017779729",
    "mangarawjp" to "/images/favicon.jpg",
    "mangabats" to "/images/favicon-bat.webp",
    "procomic" to "/favicon.svg",
    "procomic-en" to "/favicon.svg",
    "cookmana" to "/image/icon/48x48.svg",
    "kingodshojo" to "/wp-content/uploads/2024/03/wewtwt.png",
    "mangalik" to "/wp-content/mangalek.png",
    "vortexscans" to "/favicon-32x32.png",
    "onma" to "/uploads/favicon.png",
    "rocksmanga" to "/favicon.ico",
    "mangadex-ar" to "/pwa/icons/icon-180.png",
    "mangadex-en" to "/pwa/icons/icon-180.png",
    "mangadex-es" to "/pwa/icons/icon-180.png"
)

/** Build-only tool: descriptors come from the actual factory without fetching websites. */
fun main(args: Array<String>) {
    require(args.size == 2)
    val extensionId = args[0]
    val factory = Class.forName("com.pyramanga.sources.PublisherSourceFactory").getDeclaredConstructor().newInstance() as PublisherSourceFactory
    val sources = factory.create(OkHttpClient())
    require(sources.isNotEmpty() && sources.map { it.id }.distinct().size == sources.size)
    val catalog = JsonArray(sources.map { source ->
        buildJsonObject {
            put("id", source.id)
            put("name", source.name)
            put("baseUrl", source.baseUrl)
            put("lang", JsonArray(source.lang.map(::JsonPrimitive)))
            put("extensionId", extensionId)
            val icon = File("logos/${source.id}.png")
            if (icon.isFile) {
                put("logoUrl", "https://raw.githubusercontent.com/PyraApp/PyraSources/main/${icon.invariantSeparatorsPath}")
            } else siteLogoPaths[source.id]?.let { path ->
                put("logoUrl", source.baseUrl.trimEnd('/') + path)
            }
        }
    })
    File(args[1]).apply { parentFile.mkdirs(); writeText(catalog.toString()) }
}

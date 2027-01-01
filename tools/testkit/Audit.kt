package com.pyramanga.testkit

import com.pyramanga.app.domain.source.kit.SelfHealingSource
import com.pyramanga.app.domain.source.kit.auditSource
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

private object SessionCookies : CookieJar {
    private val stored = ConcurrentHashMap<String, Cookie>()
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = cookies.forEach { stored["${it.domain}|${it.path}|${it.name}"] = it }
    override fun loadForRequest(url: HttpUrl) = stored.values.filter { it.matches(url) && it.expiresAt > System.currentTimeMillis() }
}

/** With --redesign every HTML answer is rewritten first, so only a self-repairing source can pass. */
fun main(arguments: Array<String>) = runBlocking {
    val redesigned = "--redesign" in arguments
    val ids = arguments.filterNot { it.startsWith("--") }
    val repaired = ConcurrentHashMap<String, MutableSet<String>>()
    val journal = object : com.pyramanga.app.domain.source.kit.RepairJournal {
        override fun repaired(sourceId: String, stage: String) { repaired.getOrPut(sourceId) { ConcurrentHashMap.newKeySet() }.add(stage) }
    }
    val client = OkHttpClient.Builder().cookieJar(SessionCookies).callTimeout(Duration.ofSeconds(40)).addInterceptor { chain ->
        chain.proceed(if (chain.request().header("User-Agent") != null) chain.request() else chain.request().newBuilder().header("User-Agent",
            "Mozilla/5.0 (Android 14; Mobile; rv:162.0) Gecko/162.0 Firefox/162.0").build()).let { response ->
            if (!redesigned || response.header("Content-Type")?.contains("html") != true) response
            else response.newBuilder().body(redesign(response.body.string()).toResponseBody("text/html".toMediaType())).build()
        }
    }.build()
    val slots = Semaphore(6)
    val reports = installedSources(client).filter { ids.isEmpty() || it.id in ids }.map { source ->
        async(Dispatchers.IO) { slots.withPermit { withTimeoutOrNull(120_000) { auditSource(SelfHealingSource.wrap(source, journal)) } to source.id } }
    }.awaitAll()
    for ((report, id) in reports) {
        if (report == null) println("%-18s TIMEOUT".format(id))
        else println("%-18s %-9s works=%-3d entries=%-4d locked=%-3d timed=%-2d units=%-3d withheld=%-3d search=%-5s %s missing=%s repaired=%s %s".format(id,
            if (report.healthy) "OK" else report.stage.uppercase(), report.works, report.entries, report.locked, report.scheduled, report.units,
            report.withheld, report.searchFound, report.timings.entries.joinToString(" ") { "${it.key}:${it.value}" }, report.missing, repaired[id].orEmpty(), report.error.orEmpty()))
    }
    println("healthy ${reports.count { it.first?.healthy == true }} of ${reports.size}")
    client.dispatcher.executorService.shutdown()
}

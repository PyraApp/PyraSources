package com.pyramanga.app.domain.source.kit

import kotlinx.serialization.json.JsonObject
import org.jsoup.nodes.Element

/** A publisher timestamp, never an upload date or a duration inferred from adjacent chapters. */
fun chapterDeadline(raw: String): Long? {
    val value = raw.trim()
    return when {
        value.length == 10 && value.all(Char::isDigit) -> value.toLongOrNull()?.times(1000)
        value.length == 13 && value.all(Char::isDigit) -> value.toLongOrNull()
        else -> HttpMangaSource.parseIsoInstant(value)
    }?.takeIf { it > 0 }
}

private val deadlineFields = listOf("data-unlock-at", "data-unlock-time", "data-free-at", "data-ch-free-at",
    "data-available-at", "data-unlock-date", "data-unlock-timestamp", "data-free-time")
private val deadlineSelector = deadlineFields.joinToString(", ") { "[$it]" } +
    ", time[data-unlock][datetime], .countdown[data-unlock], .unlock-countdown[data-end]"

fun Element.chapterDeadline(): Long? = select(deadlineSelector).firstNotNullOfOrNull { element ->
    deadlineFields.firstNotNullOfOrNull { chapterDeadline(element.attr(it)) }
        ?: chapterDeadline(element.attr("datetime").takeIf { element.hasAttr("data-unlock") }.orEmpty())
        ?: chapterDeadline(element.attr("data-unlock"))
        ?: chapterDeadline(element.attr("data-end").takeIf { element.hasClass("unlock-countdown") }.orEmpty())
}

fun JsonObject.chapterDeadline(): Long? =
    listOf("unlock_time", "unlock_at", "unlockAt", "free_at", "freeAt", "early_access_until")
        .firstNotNullOfOrNull { chapterDeadline(str(it)) }

fun JsonObject.deniesChapterAccess(): Boolean =
    listOf("hasAccess", "has_access", "can_read").any { str(it) in setOf("false", "0") }

fun JsonObject.grantsChapterAccess(): Boolean =
    flag("has_access") || flag("hasAccess") || flag("is_purchased") || flag("isPurchased") ||
        flag("is_unlocked") || flag("isUnlocked") || flag("can_read")

fun JsonObject.proComicDeadline(): Long? {
    if (flag("lockedForever") || flag("lockedByExclusive")) return null
    chapterDeadline()?.let { return it }
    val metadata = obj("metadata") ?: return null
    // A transition from shortlink to coins is not a public release.
    if (metadata.int("stagedLockStage") == 1 || metadata.str("lockDurationExpiredAt").isNotBlank()) return null
    val start = chapterDeadline(metadata.str("lockDurationStart")) ?: return null
    val hours = metadata.long("lockDurationHours")?.takeIf { it > 0 && it <= (Long.MAX_VALUE - start) / 3_600_000L }
        ?: return null
    return start + hours * 3_600_000L
}

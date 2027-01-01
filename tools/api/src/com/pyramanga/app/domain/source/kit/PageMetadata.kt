package com.pyramanga.app.domain.source.kit

import com.pyramanga.app.domain.model.MangaStatus
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Calendar
import java.util.TimeZone

/**
 * Work information that publishing themes print next to a label. Reading the label in the site's own
 * language is more durable than a class name, and works on themes this package has never seen.
 */
object PageMetadata {
    private val AUTHOR = label("author(?:s|\\(s\\))?", "writer", "story", "المؤلف", "المؤلفون", "الكاتب", "تأليف", "المؤلف\\(ون\\)", "autor(?:es)?", "autor\\(es\\)", "guion", "作者", "著者", "原作", "작가", "글")
    private val ARTIST = label("artist(?:s|\\(s\\))?", "illustrator", "art", "الرسام", "رسم", "الرسامون", "الرسام\\(ون\\)", "artistas?", "artista\\(s\\)", "dibujante", "作画", "그림")
    private val STATUS = label("(?:publication )?status", "الحالة", "حالة العمل", "حالة", "estado", "状态", "狀態", "ステータス", "상태", "連載状況")
    private val TYPE = label("type", "النوع", "نوع العمل", "tipo", "类型", "タイプ")
    private val GENRE = label("genre(?:s|\\(s\\))?", "categories", "التصنيفات", "التصنيف", "الأنواع", "النوع", "géneros?", "generos?", "ジャンル", "类型", "分类", "題材", "장르")
    private val EMPTY = setOf("-", "—", "–", "n/a", "na", "unknown", "updating", "غير معروف", "desconocido", "tba", "?", "null", "undefined", "قيد التحديث", "更新中", "不明")
    private const val OUTSIDE = "nav, footer, aside, header, [class*=menu], [class*=sidebar], [class*=comment], [class*=related], [class*=filter]"

    private fun label(vararg names: String) = Regex("^\\s*(?:${names.joinToString("|")})\\s*[:：]?\\s*(.*)$", RegexOption.IGNORE_CASE)

    fun author(document: Document): String = firstText(listed(document, ".author-content a, [itemprop=author] [itemprop=name], [itemprop=author]"), labelled(document, AUTHOR))
    fun artist(document: Document): String = firstText(listed(document, ".artist-content a"), labelled(document, ARTIST))

    fun status(document: Document): MangaStatus = statusOf(labelled(document, STATUS, 40))

    fun statusOf(text: String): MangaStatus {
        val value = text.trim().lowercase()
        return when {
            value.isBlank() -> MangaStatus.UNKNOWN
            listOf("ongoing", "on going", "on-going", "releasing", "publishing", "active", "مستمر", "en curso", "en emision", "en emisión", "publicándose", "activo", "连载", "連載", "연재", "updating").any { it in value } -> MangaStatus.ONGOING
            listOf("hiatus", "on hold", "paused", "season end", "متوقف", "معلق", "pausa", "pausado", "休載", "휴재").any { it in value } -> MangaStatus.HIATUS
            listOf("complete", "finished", "ended", "مكتمل", "منته", "completad", "finalizad", "terminad", "完结", "完結", "完成", "완결").any { it in value } -> MangaStatus.COMPLETED
            listOf("cancel", "dropped", "discontinued", "ملغ", "abandonad", "打ち切り").any { it in value } -> MangaStatus.CANCELLED
            else -> MangaStatus.UNKNOWN
        }
    }

    fun type(document: Document): String = labelled(document, TYPE, 24).lowercase()
        .let { value -> listOf("manhwa", "manhua", "webtoon", "manga", "comic").firstOrNull { it in value } }.orEmpty()

    fun genres(document: Document): List<String> {
        val direct = document.select(".genres-content a, .seriestugenre a, .mgen a, .wd-full .mgen a, [itemprop=genre], .series-genres a, .genre-list a, .genres a")
            .names().ifEmpty {
                val title = document.select("h1").firstOrNull { it.closest(OUTSIDE) == null }
                document.select("a[rel=tag], a[href*='/genre/'], a[href*='/genres/'], a[href*='/manga-genre/'], a[href*='genre='], a[href*='genero='], a[href*='/category/'], a[href*='/tag/']")
                    .filter { it.closest(OUTSIDE) == null }.groupBy { it.parent()?.parent() }
                    .filterValues { it.size <= 30 }.maxByOrNull { (parent, links) -> links.size - if (parent != null && title != null && title in parent.select("h1")) 0 else 1 }?.value.orEmpty().names()
            }
        if (direct.isNotEmpty()) return direct
        return document.getAllElements().firstNotNullOfOrNull { element ->
            if (element.ownText().length > 30 || element.closest(OUTSIDE) != null || !GENRE.matches(element.ownText()) || element.ownText().isBlank()) return@firstNotNullOfOrNull null
            val area = element.nextElementSibling() ?: element.parent()?.nextElementSibling() ?: element.parent()
            area?.select("a, span, li, button")?.filter { it.children().isEmpty() }?.names()?.filterNot { GENRE.matches(it) }?.takeIf { it.size in 1..30 }
        }.orEmpty()
    }

    private fun List<Element>.names() = map { it.text().trim().trim(',', '،', '#') }
        .filter { it.length in 2..40 && it.lowercase() !in EMPTY && it.any(Char::isLetter) }.distinct().take(30)

    private fun listed(document: Document, selector: String) = document.select(selector).names().joinToString(", ")

    private fun labelled(document: Document, label: Regex, limit: Int = 120): String =
        labelled(document, label, limit, OUTSIDE).ifEmpty { labelled(document, label, limit, "nav, footer, header, [class*=comment], [class*=related]") }

    private fun labelled(document: Document, label: Regex, limit: Int, outside: String): String {
        for (element in document.getAllElements()) {
            val own = element.ownText().trim()
            if (own.isEmpty() || own.length > limit + 24) continue
            val inline = label.matchEntire(own)?.groupValues?.get(1)?.trim() ?: continue
            if (element.closest(outside) != null || element.tagName() in setOf("script", "style", "option", "title", "p") && inline.length > 60) continue
            val candidates = sequenceOf(inline.takeIf { ':' in own || '：' in own }, element.children().text(), element.nextElementSibling()?.text(),
                element.nextSibling()?.let { it as? org.jsoup.nodes.TextNode }?.text(), element.parent()?.takeIf { it.text().length <= limit + 40 }?.text()?.removePrefix(element.text()),
                element.parent()?.nextElementSibling()?.text())
            // The nearest text answers the label. If it is a placeholder, the site has no value to show.
            val value = candidates.filterNotNull().map { it.trim().trim(':', '：').trim() }.firstOrNull(String::isNotEmpty) ?: continue
            if (value.length <= limit) return value.takeIf { it.lowercase() !in EMPTY }.orEmpty()
        }
        return ""
    }
}

/** Release dates as sites print them: exact, spelled out, or relative, in the languages Pyra reads. */
object PublishedDate {
    private val UNITS = listOf(
        listOf("second", "sec", "ثانية", "ثوان", "ثواني", "segundo", "秒", "초") to Calendar.SECOND,
        listOf("minute", "min", "دقيقة", "دقائق", "دقيقتين", "minuto", "分", "분") to Calendar.MINUTE,
        listOf("hour", "hr", "ساعة", "ساعات", "ساعتين", "hora", "時間", "小时", "小時", "시간") to Calendar.HOUR,
        listOf("day", "يوم", "أيام", "ايام", "يومين", "día", "dia", "日", "天", "일") to Calendar.DAY_OF_YEAR,
        listOf("week", "wk", "أسبوع", "اسبوع", "أسابيع", "اسابيع", "أسبوعين", "semana", "週", "周", "주") to Calendar.WEEK_OF_YEAR,
        listOf("month", "شهر", "أشهر", "اشهر", "شهور", "شهرين", "mes", "ヶ月", "か月", "个月", "個月", "개월", "月前") to Calendar.MONTH,
        listOf("year", "yr", "سنة", "سنوات", "عام", "أعوام", "سنتين", "año", "年前", "년") to Calendar.YEAR)
    private val RELATIVE = Regex("(?i)(ago|منذ|قبل|hace|前|전)")
    private val DUAL = Regex("(دقيقتين|ساعتين|يومين|أسبوعين|شهرين|سنتين)")
    private val MONTHS = listOf(
        listOf("jan", "يناير", "كانون الثاني", "ene"), listOf("feb", "فبراير", "شباط"), listOf("mar", "مارس", "آذار"), listOf("apr", "أبريل", "ابريل", "إبريل", "نيسان", "abr"),
        listOf("may", "مايو", "أيار", "ماي"), listOf("jun", "يونيو", "حزيران", "جوان"), listOf("jul", "يوليو", "تموز", "جويلية"), listOf("aug", "أغسطس", "اغسطس", "آب", "أوت", "ago"),
        listOf("sep", "سبتمبر", "أيلول"), listOf("oct", "أكتوبر", "اكتوبر", "تشرين الأول"), listOf("nov", "نوفمبر", "تشرين الثاني"), listOf("dec", "ديسمبر", "كانون الأول", "dic"))
    private val ISO = Regex("(20\\d\\d)[-/.年](\\d{1,2})[-/.月](\\d{1,2})")
    private val NUMERIC = Regex("\\b(\\d{1,2})[-/.](\\d{1,2})[-/.](20\\d\\d|\\d\\d)\\b")
    private val YEAR = Regex("20\\d\\d")
    private val NUMBER = Regex("\\d+")

    /** Milliseconds since the epoch, or 0 when [raw] holds no date. */
    fun parse(raw: String?, now: Long = System.currentTimeMillis()): Long {
        if (raw.isNullOrBlank() || raw.length > 400) return 0L
        val text = raw.map { if (it in '٠'..'٩') '0' + (it - '٠') else it }.joinToString("").lowercase().trim()
        val today = LocalDate.ofEpochDay(Math.floorDiv(now, 86_400_000L))
        if (Regex("(?i)\\b(today|hoy|just now|new)\\b|اليوم|الآن|今日|今天|오늘").containsMatchIn(text) && text.length < 24) return now
        if (Regex("(?i)\\b(yesterday|ayer)\\b|أمس|昨日|昨天|어제").containsMatchIn(text) && text.length < 24) return now - 86_400_000L
        if (RELATIVE.containsMatchIn(text)) {
            val amount = NUMBER.find(text)?.value?.toIntOrNull() ?: if (DUAL.containsMatchIn(text)) 2 else 1
            val unit = UNITS.firstOrNull { (names, _) -> names.any { name -> if (name.first() in 'a'..'z') Regex("\\d\\s*$name|\\b$name").containsMatchIn(text) else name in text } }
            if (unit != null && amount in 0..5000) return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = now; add(unit.second, -amount) }.timeInMillis
        }
        fun day(year: Int, month: Int, day: Int): Long? = runCatching { LocalDate.of(year, month, day) }.getOrNull()
            ?.takeIf { it.year >= 2000 && it <= today.plusDays(2) }?.atStartOfDay()?.toInstant(ZoneOffset.UTC)?.toEpochMilli()
        ISO.find(text)?.destructured?.let { (y, m, d) -> day(y.toInt(), m.toInt(), d.toInt())?.let { return it } }
        MONTHS.forEachIndexed { month, names ->
            for (name in names) {
                // The day must touch the month. "Volume 3 - The May Queen" is a title, not a date.
                val number = Regex("(?<![\\p{L}\\d])(\\d{1,2})(?:st|nd|rd|th)?[\\s,.-]*(?:de\\s+)?$name(?:\\p{L}*)|(?<!\\p{L})$name\\p{L}*\\.?\\s*(\\d{1,2})(?!\\d)").find(text)
                    ?.groupValues?.drop(1)?.firstOrNull(String::isNotEmpty)?.toInt() ?: continue
                val year = YEAR.find(text)?.value?.toInt() ?: today.year
                (day(year, month + 1, number) ?: day(year - 1, month + 1, number))?.let { return it }
            }
        }
        NUMERIC.find(text)?.destructured?.let { (a, b, y) ->
            val year = y.toInt().let { if (it < 100) 2000 + it else it }
            // Day first is the convention of every source language except US English.
            (day(year, b.toInt(), a.toInt()) ?: day(year, a.toInt(), b.toInt()))?.let { return it }
        }
        return 0L
    }

    /** The date printed inside one chapter row. */
    fun of(row: Element, now: Long = System.currentTimeMillis()): Long {
        for (element in row.select("time, [class*=date], [class*=time], [class*=release], [class*=ago], [datetime], [data-date], i, small")) {
            HttpMangaSource.parseIsoInstant(element.attr("datetime").ifBlank { element.attr("data-date") }).takeIf { it > 0 }?.let { return it }
            parse(element.attr("datetime"), now).takeIf { it > 0 }?.let { return it }
            parse(element.attr("title"), now).takeIf { it > 0 }?.let { return it }
            parse(element.text().take(60), now).takeIf { it > 0 }?.let { return it }
        }
        return row.select("span, div, p, td").filter { it.children().isEmpty() && it.text().length in 4..40 }
            .firstNotNullOfOrNull { parse(it.text(), now).takeIf { date -> date > 0 } } ?: 0L
    }
}

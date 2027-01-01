package com.pyramanga.app.domain.source.kit

import com.pyramanga.app.domain.model.Chapter
import com.pyramanga.app.domain.model.Manga
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Reads a page by its shape instead of its class names. Sites rename classes and move blocks, but a
 * catalogue remains a repeated group of links with artwork, a chapter list remains a run of numbered
 * links, and a reader remains one container with most of the page's images.
 *
 * Every function returns null unless the evidence is strong. A wrong guess is worse than an error.
 */
object LayoutHealer {
    private val CHAPTER_WORDS = Regex("(?i)(chapter|chapitre|capitulo|capítulo|episode|/ch[-_/.]?\\d|chap[-_ ]?\\d|/leer/|/read(?:er)?/|فصل|الفصل|حلقة|화|話|章)")
    private val NOT_A_WORK = setOf("genre", "genres", "tag", "tags", "author", "artist", "page", "login", "register", "search", "about",
        "contact", "privacy", "terms", "dmca", "category", "status", "type", "user", "users", "profile", "blog", "news", "policy",
        "bookmark", "bookmarks", "history", "account", "team", "teams", "group", "groups", "faq", "discord", "sitemap", "feed")
    private val NOT_A_PAGE = Regex("(?i)(logo|avatar|icon|banner|sprite|emoji|badge|discord|telegram|paypal|patreon|/ads?/|gravatar|flag|cover|thumb|loading|placeholder)")
    private val IMAGE_IN_SCRIPT = Regex("""https?:(?:\\?/){2}[^"'\s<>\\]+(?:\\/[^"'\s<>\\]+)*\.(?:jpe?g|png|webp|avif)(?:\?[^"'\s<>\\]*)?""", RegexOption.IGNORE_CASE)
    private val DIGITS = Regex("\\d+")
    private const val CHROME = "header, nav, footer, aside, [role=navigation], [class*=menu], [class*=navbar], [class*=footer], [class*=comment]"
    private const val LOCKED = ".locked, .is-locked, .premium, [data-locked=true], [data-locked='1'], [data-premium=true], [class*=lock-icon], i[class*=lock]:not([class*=unlock]), svg[class*=lock]:not([class*=unlock])"

    fun works(document: Document, sourceId: String, language: String, minimum: Int = 4, identify: (String) -> String?): List<Manga>? {
        val site = document.location().toHttpUrlOrNull() ?: return null
        val groups = linkedMapOf<String, LinkedHashMap<String, MutableList<Element>>>()
        for (link in document.select("a[href]")) {
            val url = link.absUrl("href").toHttpUrlOrNull()?.takeIf { it.sameSite(site) } ?: continue
            val path = url.pathSegments.filter(String::isNotEmpty)
            val slug = path.lastOrNull() ?: continue
            if (path.size > 4 || url.encodedPath == site.encodedPath || slug.length < 3 || slug.none(Char::isLetter) && path.size < 2) continue
            if (path.any { it.lowercase() in NOT_A_WORK } || CHAPTER_WORDS.containsMatchIn(url.encodedPath)) continue
            groups.getOrPut(path.dropLast(1).joinToString("/") + "#" + path.size) { linkedMapOf() }
                .getOrPut(url.newBuilder().query(null).fragment(null).build().toString()) { mutableListOf() }.add(link)
        }
        return groups.values.mapNotNull { group ->
            val urls = group.keys
            var illustrated = 0
            val items = group.mapNotNull { (url, links) ->
                // The card is the largest ancestor which still describes only this work.
                val cards = links.map { link ->
                    var card = link
                    for (parent in link.parents().take(6)) {
                        if (parent.tagName() == "body" || parent.select("a[href]").any { other ->
                                other.absUrl("href").substringBefore('?').let { it != url && it in urls } }) break
                        card = parent
                    }
                    card
                }
                if (cards.all { it.closest(CHROME) != null }) return@mapNotNull null
                val card = cards.maxBy { it.select("img").size.coerceAtMost(1) * 1000 + it.text().length.coerceAtMost(400) }
                val image = card.select("img").firstOrNull { it.sourceImage().isNotBlank() }
                val title = firstText(
                    card.selectFirst("h1, h2, h3, h4, h5, [class*=title], [class*=name]")?.text()?.takeIf { it.length in 2..200 },
                    links.firstNotNullOfOrNull { it.attr("title").takeIf(String::isNotBlank) }, image?.attr("alt"),
                    links.map(Element::text).filter { it.length in 2..200 }.maxByOrNull(String::length))
                if (title.length < 2 || title.all { it.isDigit() || it.isWhitespace() }) return@mapNotNull null
                val id = identify(url) ?: return@mapNotNull null
                if (image != null) illustrated++
                Manga(id, sourceId, title, image?.sourceImage().orEmpty(), url, contentLanguage = language)
            }.distinctBy(Manga::id)
            if (items.size < minimum || illustrated * 10 < items.size * 6) null else items to items.size + illustrated * 2
        }.maxByOrNull { it.second }?.first
    }

    fun hasNextPage(document: Document, page: Int): Boolean =
        document.selectFirst("a[rel=next], link[rel=next], a.next, [class*=pagination] [class*=next]:not([class*=disabled])") != null ||
            document.select("[class*=pag] a[href], nav a[href]").any { link ->
                link.text().trim().toIntOrNull()?.let { it > page } == true ||
                    link.absUrl("href").toHttpUrlOrNull()?.queryParameter("page")?.toIntOrNull()?.let { it > page } == true
            }

    fun chapters(document: Document, workUrl: String, sourceId: String, workId: String, language: String): List<Chapter>? {
        val work = workUrl.toHttpUrlOrNull() ?: return null
        val slug = work.pathSegments.lastOrNull(String::isNotEmpty) ?: return null
        val groups = linkedMapOf<String, LinkedHashMap<String, Element>>()
        for (link in document.select("a[href]")) {
            val url = link.absUrl("href").toHttpUrlOrNull()?.takeIf { it.sameSite(work) } ?: continue
            if (url.encodedPath.trimEnd('/') == work.encodedPath.trimEnd('/') || link.closest("nav, footer, header") != null) continue
            if (url.queryParameter("page") != null || url.pathSegments.any { it == "page" }) continue
            val path = url.encodedPath.replace(slug, "@")
            if (path.none(Char::isDigit) && !CHAPTER_WORDS.containsMatchIn(link.text())) continue
            groups.getOrPut(DIGITS.replace(path, "#").replace(Regex("#(?:[-._]#)+"), "#").replace(Regex("(?<=#)[^/]+(?=/?$)"), "")) { linkedMapOf() }
                .merge(url.toString(), link) { old, new -> if (new.text().length > old.text().length) new else old }
        }
        val (shape, links) = groups.entries.maxByOrNull { (shape, links) ->
            links.size * (if ('@' in shape || CHAPTER_WORDS.containsMatchIn(shape.replace("#", "1"))) 4 else 1)
        } ?: return null
        val marked = '@' in shape || CHAPTER_WORDS.containsMatchIn(shape.replace("#", "1"))
        if (!marked && links.size < 5) return null
        val now = System.currentTimeMillis()
        val rows = links.map { (url, link) ->
            val row = link.parents().take(3).lastOrNull { parent -> parent.select("a[href]").map { it.absUrl("href") }.distinct().count { it in links } == 1 } ?: link
            val label = link.text().trim()
            val spoken = Regex("(?i)(?:chapter|chap|ch\\.?|episode|ep\\.?|capítulo|capitulo|الفصل|فصل|الحلقة|حلقة)\\s*[:#-]?\\s*([\\d٠-٩]+(?:[.,][\\d٠-٩]+)?)").find(label)?.groupValues?.get(1)?.replace(',', '.')
            val tail = url.toHttpUrlOrNull()!!.encodedPath.trimEnd('/').substringAfterLast(slug).ifBlank { url.substringAfterLast('/') }
            val number = HttpMangaSource.parseChapterNumber(spoken ?: label).takeIf { it >= 0 } ?: HttpMangaSource.parseChapterNumber(tail)
            val deadline = row.chapterDeadline()
            val locked = row.selectFirst(LOCKED) != null || deadline != null && deadline > now
            Chapter(url, workId, sourceId, label.take(200).ifBlank { "$number" }, number, url,
                dateUpload = PublishedDate.of(row),
                isLocked = locked, unlockAtMillis = deadline.takeIf { locked }, language = language)
        }
        val numbered = rows.filter { it.number >= 0 }
        if (numbered.size * 10 < rows.size * 7) return null
        val ascending = numbered.zipWithNext().count { (a, b) -> a.number < b.number } > numbered.size / 2
        return (if (ascending) rows.asReversed() else rows).mapIndexed { index, chapter -> chapter.copy(sourceOrder = index) }
    }

    fun pageImages(document: Document): List<String>? {
        val images = document.select("img").filter { image ->
            val url = image.sourceImage()
            url.isNotBlank() && !NOT_A_PAGE.containsMatchIn(url.substringAfter("://").substringAfter('/')) &&
                listOf("width", "height").none { side -> image.attr(side).toIntOrNull()?.let { it in 1..159 } == true }
        }
        val counts = hashMapOf<Element, Int>()
        for (image in images) for (parent in image.parents().take(5)) if (parent.tagName() !in setOf("body", "html")) counts.merge(parent, 1, Int::plus)
        val most = counts.values.maxOrNull() ?: 0
        val container = counts.entries.filter { it.value * 10 >= most * 9 }.maxByOrNull { it.key.parents().size }?.key
        val shown = container?.let { root -> images.filter { root in it.parents() }.map(Element::sourceImage).distinct() }.orEmpty()
        val embedded = document.select("script").map { script ->
            IMAGE_IN_SCRIPT.findAll(script.data()).map { it.value.replace("\\/", "/") }
                .filter { !NOT_A_PAGE.containsMatchIn(it.substringAfter("://").substringAfter('/')) }.distinct().toList()
        }.maxByOrNull(List<String>::size).orEmpty()
        val best = if (embedded.size > shown.size && embedded.size >= 3) embedded else shown
        val host = best.groupingBy { it.toHttpUrlOrNull()?.host }.eachCount().maxByOrNull { it.value }?.key
        return best.filter { it.toHttpUrlOrNull()?.host == host }.takeIf { it.size >= 2 }
    }

    fun details(document: Document, sourceId: String, workId: String, url: String, language: String): Manga? {
        fun meta(name: String) = document.selectFirst("meta[property=$name], meta[name=$name]")?.attr("content")?.trim().orEmpty()
        val heading = document.select("h1").firstOrNull { it.closest(CHROME) == null && it.text().length in 2..200 }?.text()
        val title = firstText(heading, meta("og:title").substringBefore(" | ").substringBefore(" – "))
        if (title.isBlank()) return null
        return Manga(workId, sourceId, title, meta("og:image").takeIf { it.startsWith("https://") }.orEmpty(), url,
            description = firstText(meta("og:description"), meta("description")),
            author = PageMetadata.author(document), artist = PageMetadata.artist(document), genres = PageMetadata.genres(document),
            status = PageMetadata.status(document), type = PageMetadata.type(document), contentLanguage = language)
    }

    private fun HttpUrl.sameSite(other: HttpUrl) = isHttps && host.removePrefix("www.") == other.host.removePrefix("www.")
}

package com.pyramanga.app.domain.source.kit

import com.pyramanga.app.domain.model.MangaSortOrder.LATEST
import com.pyramanga.app.domain.model.MangaSortOrder.POPULAR

/** Layouts shared by sites built on the same publishing theme. A source folder only states its address and differences. */
fun themesia(
    id: String,
    name: String,
    url: String,
    language: String,
    archive: String = "manga",
    browserCatalogue: Boolean = false,
    wordpress: String = "",
    chapterLinks: String = "#chapterlist li a[href], .eplister li a[href], .bxcl li a[href]",
    cover: String = ".thumb img, .infobox img",
    pages: String = "#readerarea img:not([src*=logo]), .reader-area img:not([src*=logo])",
    chapterLock: String = ".locked, .is-locked, .premium, [data-locked=true]",
    cards: String = ".bsx, .bixbox .utao, .listupd .bs, .page-item-detail"
) = HtmlCatalogue(
    id, name, url, language, archive,
    browse = { page, sort -> "/$archive/?order=${if (sort == POPULAR) "popular" else "update"}&page=$page" },
    search = { page, query -> "/${wordpress}?s=$query&post_type=wp-manga&paged=$page" },
    cards = cards, browserCatalogue = browserCatalogue,
    chapters = chapterLinks, pages = pages, sorts = listOf(LATEST, POPULAR),
    title = "h1.entry-title, h1.lh-title, h1", cover = cover,
    synopsis = ".entry-content[itemprop=description], .lh-synopsis, .desc", readerDom = pages,
    chapterLock = chapterLock, hasLockedChapters = true, readerState = true
)

fun madara(
    id: String, name: String, url: String, language: String, workPath: String = "manga", ajaxChapters: Boolean = false,
    previousHost: String? = null, latestOnHome: Boolean = false, browserCatalogue: Boolean = false
) = HtmlCatalogue(
    id, name, url, language, workPath,
    previousHost = previousHost, browserCatalogue = browserCatalogue,
    browse = { page, sort ->
        val suffix = if (page > 1) "page/$page/" else ""
        if (latestOnHome && sort == LATEST) "/$suffix"
        else "/manga/$suffix?m_orderby=${if (sort == POPULAR) "views" else "latest"}"
    },
    search = { page, query -> "/${if (page > 1) "page/$page/" else ""}?s=$query&post_type=wp-manga" },
    cards = if (browserCatalogue) ".page-item-detail, .c-tabs-item__content, .bsx, .manga-item, .manga-card, a[href*='/series/']:has(img)" else ".page-item-detail, .c-tabs-item__content, .bsx, .manga-item", chapters = "li.wp-manga-chapter a[href]",
    pages = ".reading-content .page-break img, .reading-content img.wp-manga-chapter-img",
    sorts = listOf(LATEST, POPULAR),
    title = if (id == "mangalik") ".post-title h1" else ".post-title h1, .post-title h3, .manga-title h2, h1",
    cover = ".summary_image img",
    synopsis = ".description-summary .summary__content, .summary__content", hasLockedChapters = true,
    readerDom = if (browserCatalogue) ".reading-content .page-break img, .reading-content img.wp-manga-chapter-img" else null,
    chapterDocument = if (ajaxChapters) { work, page -> "${work.trimEnd('/')}/ajax/chapters/?t=$page" } else null,
    chapterForm = if (ajaxChapters) { _ -> emptyMap() } else null,
    chapterPageNumber = if (ajaxChapters) ".pagination a[data-page]" else null
)

fun ikenSeries(id: String, name: String, url: String, language: String) = HtmlCatalogue(
    id, name, url, language, "series",
    browse = { page, _ -> "/series?page=$page" }, search = null,
    cards = "a[href^='/series/']:has(img[alt])",
    chapters = "a[href^='/series/'][href*='/chapter-']:has(img[alt])",
    chapterTitle = "span.font-semibold, span.font-medium, p.font-semibold",
    pages = "img[data-reader-page-image], .comic-images-wrapper figure img",
    next = "a[rel=next], a[aria-label='Next page']",
    novelLabel = "span:matchesOwn((?i)^\\s*(?:novel|رواية)\\s*$)",
    // Azora also uses an unlabeled padlock over the thumbnail of paid releases.
    chapterLock = ".locked, [data-locked=true], [data-premium=true], svg path[d^='M12 1.5a5.25']", hasLockedChapters = true
)

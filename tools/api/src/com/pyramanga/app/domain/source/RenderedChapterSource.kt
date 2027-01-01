package com.pyramanga.app.domain.source

/** Optional fallback for chapter pages whose public images render in a browser. */
interface RenderedChapterSource {
    fun renderedChapterRequest(chapterUrl: String): RenderedChapterRequest?
}

data class RenderedChapterRequest(
    val url: String,
    val imageSelector: String,
    /** The slots whose picture is already the finished page. Its file is used as it is, which is faster and sharper. */
    val pictureSelector: String = ""
)

/** The site only works for a phone's browser when it asks for the desktop site, as its menu offers. */
interface DesktopSite

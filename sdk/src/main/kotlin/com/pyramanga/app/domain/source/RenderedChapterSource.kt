package com.pyramanga.app.domain.source

/** Optional fallback for chapter pages whose public images render in a browser. */
interface RenderedChapterSource {
    fun renderedChapterRequest(chapterUrl: String): RenderedChapterRequest?
}

data class RenderedChapterRequest(
    val url: String,
    val imageSelector: String
)

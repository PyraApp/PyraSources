package com.pyramanga.app.domain.source

import com.pyramanga.app.domain.model.ChapterContent

/** What the entries of a work contain. Library, history, updates and downloads are shared by all kinds. */
enum class ContentKind { MANGA, ANIME, NOVEL }

/** A playable rendition of one episode. [url] is a media file or an HLS/DASH manifest, never a web page. */
data class VideoStream(
    val url: String,
    /** The name the source gives this rendition, for example "1080p". */
    val label: String,
    val height: Int? = null,
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<SubtitleTrack> = emptyList(),
    val mimeType: String? = null
)

data class SubtitleTrack(val url: String, val language: String, val label: String = language)

/**
 * One server offering one episode in one quality. The list comes from the site's own text, so showing it
 * downloads no video at all. [id] only has a meaning for the source that produced it.
 */
data class VideoServer(
    val id: String,
    /** The server's own name, for example "mega". */
    val name: String,
    /** The quality as the site names it, for example "1080p" or "FHD". */
    val quality: String,
    val height: Int? = null,
    /** Size of the whole episode, only when the site publishes it. */
    val sizeBytes: Long? = null,
    val version: VideoVersion? = null,
    /** The site only plays this server on its own page, so it opens in the browser engine. */
    val opensInBrowser: Boolean = false
)

enum class VideoVersion { SUB, DUB }

/** How a chosen server opens. Addresses often expire, so this is asked for right before playback. */
sealed interface VideoAccess {
    data class Stream(val video: VideoStream) : VideoAccess
    data class Page(val url: String) : VideoAccess
}

/** Episodes reuse the chapter model, so progress, locks and countdowns behave the same everywhere. */
interface AnimeSource : MangaSource {
    override val kind: ContentKind get() = ContentKind.ANIME

    /** Every server with its quality, best first. Must not touch a video file. */
    suspend fun getServers(episodeUrlOrId: String): List<VideoServer>

    /** Opens the one server the viewer chose. */
    suspend fun openServer(episodeUrlOrId: String, server: VideoServer): VideoAccess

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent =
        throw SourceException(SourceErrorKind.NOT_FOUND, id, "Episodes contain video, not pages")
}

/** One readable unit of a novel. Markup is reduced to these blocks before it reaches the reader. */
sealed interface NovelBlock {
    data class Heading(val text: String) : NovelBlock
    data class Paragraph(val text: String) : NovelBlock
    data class Illustration(val url: String, val headers: Map<String, String> = emptyMap()) : NovelBlock
    data object Break : NovelBlock
}

data class NovelText(val blocks: List<NovelBlock>, val webUrl: String, val title: String = "")

interface NovelSource : MangaSource {
    override val kind: ContentKind get() = ContentKind.NOVEL

    suspend fun getText(chapterUrlOrId: String): NovelText

    override suspend fun getChapterContent(chapterUrlOrId: String): ChapterContent =
        throw SourceException(SourceErrorKind.NOT_FOUND, id, "Novel chapters contain text, not pages")
}

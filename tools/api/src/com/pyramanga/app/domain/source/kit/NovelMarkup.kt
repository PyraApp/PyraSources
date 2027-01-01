package com.pyramanga.app.domain.source.kit

import com.pyramanga.app.domain.source.NovelBlock
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/** Reduces a chapter's markup to plain blocks. Scripts, notes to visitors and hidden text never reach the reader. */
object NovelMarkup {
    private val HEADINGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    private val BLOCKS = setOf("p", "div", "section", "article", "blockquote", "li", "ul", "ol", "table", "tr", "center", "dd", "dt", "dl", "pre", "figure") + HEADINGS
    private const val HIDDEN = "script, style, noscript, iframe, button, form, ins, sup.reference, .mw-editsection, .noprint, .ws-noexport, .author-note-portlet, rp, [hidden], [style*='display:none'], [style*='display: none']"

    fun blocks(root: Element, headers: Map<String, String> = emptyMap()): List<NovelBlock> {
        val content = root.clone().apply { select(HIDDEN).remove() }
        val result = mutableListOf<NovelBlock>()
        val line = StringBuilder()
        fun flush(heading: Boolean = false) {
            val text = line.toString().replace('\u00a0', ' ').replace(Regex("[ \\t\\r\\n]+"), " ").trim()
            line.clear()
            when {
                text.isEmpty() -> Unit
                text.length < 40 && text.none(Char::isLetterOrDigit) -> if (result.lastOrNull() !is NovelBlock.Break) result += NovelBlock.Break
                heading -> result += NovelBlock.Heading(text)
                else -> result += NovelBlock.Paragraph(text)
            }
        }
        fun visit(node: Node) {
            when (node) {
                is TextNode -> line.append(node.wholeText)
                is Element -> when (node.tagName()) {
                    "br" -> flush()
                    "hr" -> { flush(); if (result.lastOrNull() !is NovelBlock.Break) result += NovelBlock.Break }
                    "img" -> node.sourceImage().takeIf(String::isNotBlank)?.let { flush(); result += NovelBlock.Illustration(it, headers) }
                    // The reading of a kanji follows it in brackets.
                    "rt" -> line.append('（').append(node.text()).append('）')
                    in BLOCKS -> { flush(); node.childNodes().forEach(::visit); flush(node.tagName() in HEADINGS) }
                    else -> node.childNodes().forEach(::visit)
                }
            }
        }
        visit(content)
        flush()
        return result.dropWhile { it is NovelBlock.Break }.dropLastWhile { it is NovelBlock.Break }
    }
}

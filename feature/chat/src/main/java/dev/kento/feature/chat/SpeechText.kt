package dev.kento.feature.chat

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.*
import org.commonmark.parser.Parser

/** Speak the prose, not the markup, URLs, math, fenced examples or alt text of generated images. */
internal object SpeechText {
    private val parser = Parser.builder().extensions(listOf(TablesExtension.create(), StrikethroughExtension.create())).build()
    private val url = Regex("""(?i)\b(?:https?://|www\.)[^\s]+""")
    private val spaces = Regex("""\s+""")
    private val beforePunctuation = Regex("""\s+([,.:;!?…])""")

    fun prepare(markdown: String): String {
        val root = parser.parse(liftMath(markdown).text)
        val out = StringBuilder()
        // An iterative traversal also handles deeply nested lists in a model's answer.
        var node: Node? = root.firstChild
        while (node != null) {
            val current = node
            when (current) {
                is Text -> out.append(current.literal)
                is Code, is HtmlBlock, is FencedCodeBlock, is IndentedCodeBlock, is Image,
                is HardLineBreak, is SoftLineBreak, is Block, is TableCell -> out.append(' ')
            }
            if (current !is Image && current.firstChild != null) node = current.firstChild
            else {
                while (node != null && node.next == null) node = node.parent
                node = node?.next
            }
        }
        return out.toString().replace(mathMark, " ").replace(url, " ")
            .replace(spaces, " ").replace(beforePunctuation, "$1").trim()
            .takeIf { it.any(Char::isLetterOrDigit) }.orEmpty()
    }

    /** Both Android TTS and cloud voices bound each request. Never split a surrogate pair. */
    fun parts(text: String, max: Int = 3_800): Sequence<String> = sequence {
        require(max >= 2)
        var offset = 0
        while (offset < text.length) {
            var end = minOf(offset + max, text.length)
            if (end < text.length) {
                val floor = offset + max / 2
                val sentence = text.lastIndexOfAny(charArrayOf('.', '?', '!', '…', '\n'), end - 1)
                val space = text.lastIndexOf(' ', end - 1)
                if (sentence >= floor) end = sentence + 1
                else if (space >= floor) end = space + 1
                if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
            }
            val part = text.substring(offset, end).trim()
            if (part.isNotBlank()) yield(part)
            offset = end
        }
    }
}

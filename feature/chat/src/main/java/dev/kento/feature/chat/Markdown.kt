package dev.kento.feature.chat

import dev.kento.core.text.tr

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kento.core.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.node.*
import org.commonmark.node.Text as MarkdownText
import org.commonmark.parser.Parser
import androidx.compose.foundation.text.appendInlineContent
import org.commonmark.ext.gfm.tables.*
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints

private val extensions = listOf(TablesExtension.create(), StrikethroughExtension.create())
private val parser = Parser.builder().extensions(extensions).build()
private fun Node.children() = generateSequence(firstChild) { it.next }

/** One parsed answer: the Markdown tree and its formulas, drawn off the main thread. */
internal class Rendered(val root: Node, val math: List<MathArt>, val formulas: List<Formula>)

/** Formulas of the answer being drawn, so paragraphs, lists and table cells all find theirs. */
private val LocalMath = staticCompositionLocalOf<Rendered?> { null }

/**
 * Text without formulas up to this size is parsed during composition: a few milliseconds, cheaper than drawing the raw
 * text first and the formatted one a frame later (which also flashed raw `**` and `|`). Longer text and formulas
 * (JLatexMath draws them) are parsed off the main thread.
 */
private const val QUICK_PARSE_CHARS = 12_000

private fun render(lifted: MathSource, textPx: Float): Rendered {
    return Rendered(parser.parse(lifted.text), drawMath(lifted.formulas, textPx, Paper.toArgb()), lifted.formulas)
}

@Composable
fun Markdown(source: String, cacheResult: Boolean = true) {
    val density = LocalDensity.current
    val textPx = with(density) { ReadingStyle.fontSize.toPx() }
    // A growing tail is almost never reused. Do not evict completed replies from the LRU
    // with every new prefix; remember() still shares it across unrelated recompositions.
    val cache = if (cacheResult) LocalChatRenderCache.current?.parsed else null
    val quick = remember(source, textPx, cache) {
        val key = source to textPx
        cache?.get(key) ?: if (source.length <= QUICK_PARSE_CHARS)
            liftMath(source).takeIf { it.formulas.isEmpty() }?.let { render(it, textPx) }?.also { cache?.put(key, it) }
            else null
    }
    val document = quick ?: key(source, textPx, cache) {
        produceState<Rendered?>(null) {
            value = withContext(Dispatchers.Default) { render(liftMath(source), textPx).also { cache?.put(source to textPx, it) } }
        }.value
    }
    if (document == null) Text(source, color = Paper, style = ReadingStyle)
    else CompositionLocalProvider(LocalMath provides document) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            document.root.children().forEach { Block(it) }
        }
    }
}

@Composable
private fun Block(node: Node) {
    when (node) {
        is FencedCodeBlock -> CodeBlock(node.info.substringBefore(' '), node.literal.removeSuffix("\n"))
        is IndentedCodeBlock -> CodeBlock("", node.literal.removeSuffix("\n"))
        is Heading -> RichText(node, Modifier.padding(top = 6.dp), TextStyle(fontWeight = FontWeight.SemiBold,
            fontSize = (23 - 1.5f * node.level.coerceAtMost(5)).sp, lineHeight = (30 - 1.5f * node.level.coerceAtMost(5)).sp))
        is BulletList, is OrderedList -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            node.children().forEachIndexed { i, child -> Row {
                Text(if (node is OrderedList) "${node.markerStartNumber + i}." else "•", Modifier.widthIn(min = 22.dp), style = ReadingStyle, color = if (node is OrderedList) Muted else Paper)
                Column { child.children().forEach { Block(it) } }
            } }
        }
        is BlockQuote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Spacer(Modifier.width(2.dp).fillMaxHeight().background(Line))
            Column(Modifier.padding(start = 12.dp)) { node.children().forEach { Block(it) } }
        }
        is ThematicBreak -> HorizontalDivider(color = Line)
        is TableBlock -> Table(node)
        is org.commonmark.node.Paragraph -> {
            // A formula alone in its paragraph ($$…$$ on its own lines) is drawn as a display block.
            val only = (node.firstChild as? MarkdownText)?.takeIf { node.firstChild == node.lastChild }?.literal?.trim()
            val index = only?.let { mathMark.matchEntire(it) }?.groupValues?.get(1)?.toIntOrNull()
            val math = LocalMath.current
            if (index != null && math != null && math.formulas.getOrNull(index)?.display == true) MathBlock(math.math[index], math.formulas[index].latex)
            else RichText(node)
        }
        else -> RichText(node)
    }
}

/** Inline Markdown with its formulas: drawn ones as inline pictures, unparsable ones as readable text. */
@Composable
private fun RichText(node: Node, modifier: Modifier = Modifier, style: TextStyle = ReadingStyle) {
    val math = LocalMath.current
    val text = remember(node, math) { inline(node, math) }
    Text(text, modifier, color = Paper, style = ReadingStyle.merge(style), inlineContent = mathInline(text, math?.math.orEmpty()))
}

private fun inline(root: Node, math: Rendered?): AnnotatedString = buildAnnotatedString {
    fun literal(text: String) {
        var last = 0
        for (match in mathMark.findAll(text)) {
            append(text, last, match.range.first)
            val index = match.groupValues[1].toIntOrNull() ?: -1
            val art = math?.math?.getOrNull(index)
            when {
                art?.drawable != null -> appendInlineContent("math$index", art.fallback.ifBlank { "∑" })
                art != null -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(art.fallback) }
                else -> append(match.value)
            }
            last = match.range.last + 1
        }
        append(text, last, text.length)
    }
    fun visit(n: Node) {
        when (n) {
            is MarkdownText -> literal(n.literal)
            is SoftLineBreak, is HardLineBreak -> append("\n")
            is Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 14.5.sp, background = SurfaceHigh, color = Accent)) { append(n.literal) }
            is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { n.children().forEach(::visit) }
            is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { n.children().forEach(::visit) }
            is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = Muted)) { n.children().forEach(::visit) }
            is Link -> {
                if (n.destination.startsWith("https://") || n.destination.startsWith("http://")) {
                    withLink(LinkAnnotation.Url(n.destination, TextLinkStyles(SpanStyle(color = Accent, textDecoration = TextDecoration.Underline)))) {
                        n.children().forEach(::visit)
                    }
                } else n.children().forEach(::visit)
            }
            is HtmlInline -> append(n.literal)
            is HtmlBlock -> append(n.literal)
            else -> n.children().forEach(::visit)
        }
    }
    visit(root)
}

/**
 * A Markdown table as a real grid: columns as wide as their widest cell (up to a limit, then the text wraps),
 * a tinted bold header, hairlines between rows, and sideways scrolling when the table is wider than the screen.
 */
@Composable
private fun Table(table: TableBlock) {
    val rows = remember(table) {
        table.children().flatMap { section -> section.children().filterIsInstance<TableRow>().map { row -> (section is TableHead) to row } }.toList()
    }
    if (rows.isEmpty()) return
    val columns = remember(rows) { rows.maxOf { (_, row) -> row.children().count() } }
    if (columns == 0) return
    val shape = RoundedCornerShape(14.dp)
    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        TableGrid(columns, Modifier.clip(shape).border(1.dp, Line.copy(alpha = .6f), shape)) {
            rows.forEachIndexed { r, (head, row) ->
                val cells = row.children().filterIsInstance<TableCell>().toList()
                for (c in 0 until columns) {
                    val cell = cells.getOrNull(c)
                    Box(Modifier.background(if (head) SurfaceHigh else if (r % 2 == 0) Night else Card)
                        .padding(horizontal = 12.dp, vertical = 8.dp)) {
                        if (cell != null) RichText(cell, style = TextStyle(fontSize = 15.sp, lineHeight = 21.sp,
                            fontWeight = if (head) FontWeight.SemiBold else FontWeight.Normal,
                            textAlign = when (cell.alignment) {
                                TableCell.Alignment.CENTER -> TextAlign.Center
                                TableCell.Alignment.RIGHT -> TextAlign.End
                                else -> TextAlign.Start
                            }))
                    }
                }
            }
        }
    }
}

/** Lays cells out row by row: each column takes its widest cell (max 260 dp), each row its tallest cell. */
@Composable
private fun TableGrid(columns: Int, modifier: Modifier, content: @Composable () -> Unit) {
    // The 1 px gaps between cells let this background show through as hairlines.
    Layout(content, modifier.background(Line.copy(alpha = .45f))) { measurables, _ ->
        val cap = 260.dp.roundToPx()
        val rowsCount = (measurables.size + columns - 1) / columns
        val widths = IntArray(columns) { c ->
            (0 until rowsCount).maxOf { r -> measurables.getOrNull(r * columns + c)?.maxIntrinsicWidth(Constraints.Infinity) ?: 0 }
                .coerceIn(48.dp.roundToPx(), cap)
        }
        // The grid is already in row-major order. Don't allocate pairs, groups and lists per measure.
        val heights = IntArray(rowsCount)
        measurables.forEachIndexed { i, cell ->
            val row = i / columns
            heights[row] = maxOf(heights[row], cell.minIntrinsicHeight(widths[i % columns]))
        }
        val placeables = measurables.mapIndexed { i, cell ->
            cell.measure(Constraints.fixed(widths[i % columns], heights[i / columns]))
        }
        val gap = 1
        val width = widths.sum() + gap * (columns - 1)
        val height = heights.sum() + gap * (rowsCount - 1).coerceAtLeast(0)
        layout(width, height) {
            var y = 0
            var x = 0
            placeables.forEachIndexed { i, cell ->
                cell.place(x, y)
                x += widths[i % columns] + gap
                if (i % columns == columns - 1) {
                    x = 0
                    y += heights[i / columns] + gap
                }
            }
        }
    }
}

@Composable
internal fun CodeBlock(language: String, code: String, streaming: Boolean = false) {
    if (!streaming && language.equals("mermaid", true)) DiagramBlock(code)
    else PlainCodeBlock(language, code, streaming)
}

@Composable
internal fun PlainCodeBlock(language: String, code: String, streaming: Boolean = false) {
    var preview by remember(code) { mutableStateOf(false) }
    if (preview) HtmlPreview(code) { preview = false }
    val pages = remember(code, streaming) { if (streaming) listOf(0) else codePageStarts(code) }
    var part by remember(code) { mutableIntStateOf(0) }
    val shown = remember(code, part, streaming) {
        if (streaming) code.takeLast(10_000)
        else code.substring(pages[part], pages.getOrNull(part + 1) ?: code.length)
    }
    val syntax = when {
        streaming -> AnnotatedString(shown)
        // Tiny snippets need one layout, not a plain frame followed by a highlighted frame.
        // Bound both lexer inputs. Keep the result only for this composition, never in a shared cache.
        shown.length <= 192 && language.length <= 40 -> remember(shown, language) { highlight(shown, language) }
        else -> key(shown, language) {
            produceState(AnnotatedString(shown), shown, language) {
                value = withContext(Dispatchers.Default) { highlight(shown, language) }
            }.value
        }
    }
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(18.dp))
        .border(1.dp, Line.copy(alpha = .4f), RoundedCornerShape(18.dp)).padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 14.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(language.ifBlank { tr("Код") }, Modifier.weight(1f), color = Muted, fontSize = 12.sp)
            if (!streaming && (language.equals("html", true) || language.equals("htm", true)))
                TextButton({ preview = true }) { Text(tr("Предпросмотр")) }
            CopyAction(code, tr("Скопировать код"))
        }
        if (pages.size > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            ToolButton(Glyph.Back, tr("Предыдущая часть кода"), { part-- }, enabled = part > 0)
            Text("${part + 1} / ${pages.size}", color = Muted, fontSize = 12.sp)
            ToolButton(Glyph.Right, tr("Следующая часть кода"), { part++ }, enabled = part < pages.lastIndex)
        }
        if (streaming && shown.length < code.length) Text("…", color = Muted)
        Text(syntax, Modifier.padding(end = 10.dp).horizontalScroll(rememberScrollState()), color = Paper,
            fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp, softWrap = false)
    }
}

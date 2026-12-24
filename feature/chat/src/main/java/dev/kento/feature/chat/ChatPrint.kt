package dev.kento.feature.chat

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintManager
import android.util.Base64
import android.webkit.WebView
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Image
import org.commonmark.node.Node
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.commonmark.renderer.NodeRenderer
import org.commonmark.renderer.html.HtmlRenderer
import org.commonmark.renderer.html.HtmlWriter
import java.io.ByteArrayOutputStream

private val printExtensions = listOf(TablesExtension.create(), StrikethroughExtension.create())
private val printParser = Parser.builder().extensions(printExtensions).build()

internal const val PRINT_HEAD = """<!doctype html><html><head><meta charset="utf-8">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
    <style>
    @page { margin: 14mm }
    body { color:#17171a; font: 11pt/1.48 sans-serif; overflow-wrap:anywhere }
    section + section { break-before:page }
    h1,h2,h3 { break-after:avoid; line-height:1.25 }
    h1 { font-size:18pt } h2 { font-size:12pt; margin-top:20pt; border-top:1pt solid #ddd; padding-top:8pt }
    th,td { border:0.6pt solid #888; padding:4pt; text-align:left } tr { break-inside:avoid }
    table { border-collapse:collapse; max-width:100%; font-size:10pt }
    blockquote { color:#555; border-left:2pt solid #bbb; margin-left:0; padding-left:10pt }
    code { font-family:monospace; font-size:10pt } pre { white-space:pre-wrap; padding:8pt; border:0.6pt solid #ccc }
    img { max-width:100%; vertical-align:middle } img.block { display:block; margin:10pt auto }
    a { color:#155376; text-decoration:none }
    </style></head><body>"""

private class PrintNodes(private val writer: HtmlWriter, private val math: List<Formula>) : NodeRenderer {
    override fun getNodeTypes(): Set<Class<out Node>> = setOf(FencedCodeBlock::class.java, Text::class.java, Image::class.java)

    override fun render(node: Node) {
        when (node) {
            is FencedCodeBlock -> {
                val code = node.literal
                writer.raw("<pre><code>")
                var end = 0
                syntaxTokens(code, node.info.orEmpty()) { start, stop, ink ->
                    writer.text(code.substring(end, start))
                    writer.raw("<span style=\"color:${ink.paper}\">")
                    writer.text(code.substring(start, stop))
                    writer.raw("</span>")
                    end = stop
                }
                writer.text(code.substring(end))
                writer.raw("</code></pre>")
            }
            is Text -> {
                val literal = node.literal
                var end = 0
                for (match in mathMark.findAll(literal)) {
                    writer.text(literal.substring(end, match.range.first))
                    val formula = match.groupValues[1].toIntOrNull()?.let { math.getOrNull(it) }
                    if (formula == null) writer.text(match.value) else printFormula(formula)
                    end = match.range.last + 1
                }
                writer.text(literal.substring(end))
            }
            // No network requests, tracking pixels or reading file URIs when printing an answer.
            is Image -> writer.text((node.firstChild as? Text)?.literal ?: node.title.orEmpty())
        }
    }

    private fun printFormula(formula: Formula) {
        val art = drawMath(listOf(formula), 38f, Color.BLACK).first()
        val drawable = art.drawable
        if (drawable == null || drawable.intrinsicWidth > 8_192 || drawable.intrinsicHeight > 4_096 ||
            drawable.intrinsicWidth.toLong() * drawable.intrinsicHeight > 2_000_000) {
            writer.text(art.fallback)
            return
        }
        val bitmap = createBitmap(drawable.intrinsicWidth, drawable.intrinsicHeight, Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0, 0, bitmap.width, bitmap.height)
            drawable.draw(Canvas(bitmap))
            val bytes = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            val data = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            val klass = if (formula.display) "block" else "inline"
            val width = (bitmap.width / 2.5f).toInt().coerceAtLeast(1)
            writer.raw("<img class=\"$klass\" width=\"$width\" src=\"data:image/png;base64,$data\">")
        } finally { bitmap.recycle() }
    }
}

/** CommonMark alone generates markup. Literal HTML in the transcript is text, not an active document. */
internal fun printSection(markdown: String): String {
    val source = liftMath(markdown)
    val renderer = HtmlRenderer.builder().extensions(printExtensions).escapeHtml(true).sanitizeUrls(true)
        .nodeRendererFactory { PrintNodes(it.writer, source.formulas) }.build()
    return "<section>" + renderer.render(printParser.parse(source.text)) + "</section>"
}

private tailrec fun Context.activity(): Activity = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> error("Activity")
}

/** The manager keeps this adapter alive until completion/cancellation, not just until the chooser opens. */
private class PrintJob(private val view: WebView, name: String) : PrintDocumentAdapter() {
    private val document = view.createPrintDocumentAdapter(name)
    override fun onStart() = document.onStart()
    override fun onLayout(old: PrintAttributes?, new: PrintAttributes, cancel: CancellationSignal, callback: LayoutResultCallback, extras: Bundle?) =
        document.onLayout(old, new, cancel, callback, extras)
    override fun onWrite(pages: Array<out PageRange>, destination: ParcelFileDescriptor, cancel: CancellationSignal, callback: WriteResultCallback) =
        document.onWrite(pages, destination, cancel, callback)
    override fun onFinish() {
        try { document.onFinish() } finally { view.destroy() }
    }
}

/** Useful for offline QA: exactly the document passed to the system printer for a single chat. */
@androidx.annotation.VisibleForTesting
fun printableTranscript(markdown: String): String = PRINT_HEAD + printSection(markdown) + "</body></html>"

internal suspend fun printChat(context: Context, html: String) {
    val activity = context.activity()
    val manager = checkNotNull(activity.getSystemService(PrintManager::class.java))
    val view = WebView(activity)
    var handedOff = false
    try {
        val loaded = CompletableDeferred<Unit>()
        view.staticPage()
        view.webViewClient = object : StaticClient(gone = { loaded.completeExceptionally(IllegalStateException()) }) {
            override fun onPageFinished(view: WebView, url: String) { loaded.complete(Unit) }
        }
        view.loadStatic(html)
        withTimeout(30_000L) { loaded.await() }
        check(!activity.isFinishing && !activity.isDestroyed)
        val name = "Kento"
        val attrs = PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build()
        checkNotNull(manager.print(name, PrintJob(view, name), attrs))
        handedOff = true
    } finally {
        if (!handedOff) view.destroy()
    }
}

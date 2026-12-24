package dev.kento.feature.chat

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.view.View
import android.webkit.*
import dev.kento.core.text.tr
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume

internal data class DiagramResult(val bitmap: Bitmap? = null, val error: String = "")

/** One lazy off-screen page per chat, never held by a process singleton. Only two packaged scripts
 * run in it. No activity reference or native JS bridge. */
internal class DiagramRenderer {
    private companion object {
        const val ROOT = "https://diagrams.kento.invalid/"
        const val PAGE = """<!doctype html><html><head><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src https://diagrams.kento.invalid; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
        <script src="mermaid.js"></script><script src="diagram.js"></script></head><body></body></html>"""
    }
    private val mutex = Mutex()
    private var page: WebView? = null
    private var loaded = CompletableDeferred<Unit>()
    private var job = 0L
    private var closed = false

    /** Called from the owning composition's onDispose, on the same main thread as render. */
    fun close() {
        closed = true
        releasePage()
    }

    private fun releasePage() {
        val view = page
        page = null
        loaded.cancel()
        view?.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newPage(context: Context): WebView {
        val app = context.applicationContext
        val ready = CompletableDeferred<Unit>()
        loaded = ready
        val view = WebView(app)
        page = view
        view.staticPage()
        view.settings.javaScriptEnabled = true
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 960)
        view.webViewClient = object : StaticClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val stream = runCatching {
                    when (request.url.toString()) {
                        // AAPT strips the .gz suffix and repacks the expanded script in the APK.
                        ROOT + "mermaid.js" -> try { app.assets.open("mermaid-12.4.1.min.js") }
                            catch (_: java.io.FileNotFoundException) { GZIPInputStream(app.assets.open("mermaid-12.4.1.min.js.gz")) }
                        ROOT + "diagram.js" -> app.assets.open("diagram.js")
                        else -> null
                    }
                }.getOrNull()
                return if (stream == null) super.shouldInterceptRequest(view, request)
                    else WebResourceResponse("application/javascript", "UTF-8", stream)
            }
            override fun onPageFinished(view: WebView, url: String) { ready.complete(Unit) }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                ready.completeExceptionally(IllegalStateException())
                if (page === view) releasePage()
                return true
            }
        }
        view.loadDataWithBaseURL(ROOT, PAGE, "text/html", "UTF-8", null)
        return view
    }

    private suspend fun WebView.js(source: String): String = suspendCancellableCoroutine { continuation ->
        evaluateJavascript(source) { value -> if (continuation.isActive) continuation.resume(value ?: "null") }
    }

    private suspend fun renderNow(context: Context, source: String): DiagramResult {
        val view = page ?: newPage(context)
        loaded.await()
        check(page === view)
        val task = ++job
        val input = JsonPrimitive(source).toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        var encoded = "null"
        try {
            check(view.js("if(typeof window.kentoDiagram==='function'){ window.kentoDiagram($task,$input); true; }else{ false; }") == "true")
            while (encoded == "null") {
                delay(60)
                check(page === view)
                encoded = view.js("window.kentoJob === $task ? window.kentoResult : null")
            }
        } finally {
            // An in-flight JS promise may still resolve after the user has left this chat.
            if (page === view) view.evaluateJavascript(
                "if(window.kentoJob===$task){window.kentoJob=null; window.kentoResult=null}", null)
        }
        return withContext(Dispatchers.Default) {
            val data = Json.parseToJsonElement(encoded).jsonPrimitive.content
            val prefix = "data:image/png;base64,"
            if (!data.startsWith(prefix)) DiagramResult(error = data.take(180).ifBlank { "Mermaid" })
            else {
                val bytes = Base64.decode(data.substring(prefix.length), Base64.NO_WRAP)
                DiagramResult(bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)))
            }
        }
    }

    suspend fun render(
        context: Context, source: String, cache: RenderCache<String, DiagramResult>?
    ): DiagramResult = withContext(Dispatchers.Main.immediate) {
        mutex.withLock {
            if (closed) throw CancellationException("Diagram owner disposed")
            cache?.get(source)?.let { return@withLock it }
            if (source.length > 30_000) return@withLock DiagramResult(error = tr("Слишком большая диаграмма"))
            // Mermaid init directives/front matter must not change the renderer's security policy.
            if (source.trimStart().startsWith("---") || source.contains(Regex("""%%\s*\{""")))
                return@withLock DiagramResult(error = tr("Настройки внутри диаграммы не поддерживаются"))
            val result = try { withTimeout(18_000L) { renderNow(context, source) } }
                catch (_: TimeoutCancellationException) {
                    releasePage()
                    currentCoroutineContext().ensureActive()
                    DiagramResult(error = tr("Время отрисовки истекло"))
                } catch (e: CancellationException) {
                    releasePage()
                    throw e
                } catch (_: Exception) {
                    releasePage()
                    DiagramResult(error = tr("Не удалось отрисовать диаграмму"))
                }
            cache?.put(source, result)
            result
        }
    }
}

package dev.kento.feature.chat

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import android.webkit.*
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.media.previewDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun WebView.staticPage(external: Boolean = false) {
    settings.apply {
        javaScriptEnabled = false
        javaScriptCanOpenWindowsAutomatically = false
        allowFileAccess = false
        allowContentAccess = false
        domStorageEnabled = false
        setGeolocationEnabled(false)
        blockNetworkLoads = !external
        cacheMode = WebSettings.LOAD_NO_CACHE
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        setSupportMultipleWindows(false)
    }
    setDownloadListener { _, _, _, _, _ -> }
    isLongClickable = false
    setOnLongClickListener { true }
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
}

internal fun WebView.loadStatic(html: String) {
    // A data: document has an opaque origin (no host, cookies or shared local storage).
    loadData(Base64.encodeToString(html.toByteArray(), Base64.NO_WRAP), "text/html", "base64")
}

internal open class StaticClient(
    private val external: Boolean = false,
    private val gone: () -> Unit = {},
    private val link: (Uri) -> Unit = {}
) : WebViewClient() {
    /**
     * All WebViews of the app share one renderer. When it dies (a heavy page, low memory), Android kills the app
     * unless every one of them takes the news; a dead view can only be thrown away.
     */
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        gone()
        return true
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val scheme = request.url.scheme
        if (scheme == "data" || external && !request.isForMainFrame && scheme == "https" && request.method == "GET") return null
        return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), null)
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val uri = request.url
        if (request.isForMainFrame && request.hasGesture() && !uri.host.isNullOrBlank() &&
            (uri.scheme == "https" || uri.scheme == "http") && uri.userInfo == null) link(uri)
        return true
    }
}

internal fun previewView(context: Context, html: String, external: Boolean, gone: () -> Unit, link: (Uri) -> Unit) =
    WebView(context).apply {
        staticPage(external)
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        webViewClient = StaticClient(external, gone, link)
        setBackgroundColor(Color.WHITE)
        loadStatic(html)
    }

@Composable
internal fun HtmlPreview(source: String, close: () -> Unit) {
    val context = LocalContext.current
    var external by remember(source) { mutableStateOf(false) }
    var destination by remember(source) { mutableStateOf<Uri?>(null) }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Night).systemBarsPadding()) {
            ScreenBar(tr("Предпросмотр"), close)
            key(source, external) {
                var crashed by remember { mutableStateOf(false) }
                val document by produceState<String?>(null) {
                    value = try { withContext(Dispatchers.Default) { previewDocument(source, external) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { "" }
                }
                val html = document
                // WebView can paint past its AndroidView bounds and obscure the header and consent text.
                Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                    when {
                        html == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        html.isEmpty() || crashed -> Notice(tr("Не удалось открыть HTML"))
                        else -> AndroidView(
                            factory = { ctx -> previewView(ctx, html, external, { crashed = true }) { destination = it } },
                            modifier = Modifier.fillMaxSize(),
                            onRelease = { page -> page.stopLoading(); page.destroy() },
                            update = {}
                        )
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (!external) Hint(tr("Сеть отключена. Внешние ресурсы могут раскрыть сайтам ваш IP-адрес."))
                CardAction(if (external) tr("Отключить внешние ресурсы") else tr("Загрузить внешние ресурсы"), { external = !external })
            }
        }
        destination?.let { uri ->
            AlertDialog(onDismissRequest = { destination = null }, containerColor = Panel, shape = RoundedCornerShape(28.dp),
                title = { Text(tr("Открыть ссылку в браузере?")) }, text = { Text(uri.toString().take(400)) },
                confirmButton = { TextButton({
                    destination = null
                    try { context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
                    catch (_: Exception) { Toast.makeText(context, tr("Не удалось открыть ссылку"), Toast.LENGTH_SHORT).show() }
                }) { Text(tr("Открыть")) } },
                dismissButton = { TextButton({ destination = null }) { Text(tr("Отмена")) } })
        }
    }
}

package dev.kento.app

import android.app.Application
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import dev.kento.data.net.Provider
import dev.kento.data.web.*
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

class KentoTestRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application =
        super.newApplication(cl, TestApp::class.java.name, context)
}
class TestApp : KentoApp() {
    override fun onCreate() {
        super.onCreate()
        // Journeys check Russian texts whatever the emulator's locale.
        dev.kento.core.text.I18n.force(dev.kento.core.text.I18n.RU)
        // The one-time notification question is a system dialog that would cover the screen under test.
        getSharedPreferences("kento.ui", MODE_PRIVATE).edit().putBoolean("askedNotifications", true).commit()
    }
    /** Background fact reading would take mock replies queued for the chat; the memory journey schedules it itself. */
    override fun scheduleMemory() {}
    /** Each test starts from a fresh screen; a reply left running by the previous test must not leak into it. */
    @Volatile override var keepRepliesAfterScreen = false
    /** Journeys start in the chat; the welcome screen has its own check. */
    override val showWelcome = false
    /** Journeys queue exact mock replies; an extra title request after the first answer would take one of them. */
    override val nameChat: suspend (dev.kento.data.settings.Settings, String) -> String? = { _, _ -> null }
    @Volatile var searchHtml: String? = null
    @Volatile var fixturePage: ReadPage? = null
    @Volatile var scriptedSearch: (suspend (List<SearchQuery>) -> List<SearchResult>)? = null
    override val web: SearchAccess by lazy {
        // DuckDuckGo is asked over HTTP first; the fixture page answers there as well, so a bot-check fixture still
        // sends the search on to the WebView tab, as a real check does.
        // Only the opt-in live suite may read public sites; every other journey reads pages from its own server.
        val live = InstrumentationRegistry.getArguments().getString("publicApis") == "true"
        val duck: suspend (String, String?) -> String = { q, period -> searchHtml ?: dev.kento.data.web.duckDuckGoLite(q, period) }
        val network = if (live) WebAccess(searchBrowser, duckHttp = duck)
            else WebAccess(searchBrowser, renderer = AndroidPageRenderer(this), duckHttp = duck,
                pageClient = loopback.newBuilder().followRedirects(false).build(), wikipedia = false)
        object : SearchAccess by network {
            override suspend fun searchRound(settings: dev.kento.data.settings.WebSettings, queries: List<SearchQuery>) =
                scriptedSearch?.invoke(queries) ?: network.searchRound(settings, queries)
            override suspend fun read(hit: SearchHit, question: String) =
                fixturePage?.takeIf { it.url == hit.url } ?: network.read(hit, question)
            override suspend fun peek(hit: SearchHit) = fixturePage?.takeIf { it.url == hit.url } ?: network.peek(hit)
        }
    }
    override val searchBrowser by lazy { DuckDuckGoSearch(this) { view, url ->
        val fixture = searchHtml
        if (fixture == null) view.loadUrl(url)
        else view.loadDataWithBaseURL(url, fixture, "text/html", "utf-8", null)
    } }
    val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
    /**
     * Loopback only, even between journeys when a previous fixture key could trigger a catalog refresh.
     * Opt-in live smoke tests construct their own client and never share credentials with this one.
     */
    @Volatile var apiBase: String? = null
    @Volatile var imageBase: String? = null
    override val api by lazy {
        val offline = "http://127.0.0.1:1/v1"
        Provider(loopback, base = { apiBase ?: offline }, imageBase = { imageBase ?: apiBase ?: offline })
    }
    private val loopback by lazy {
        val tls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager)
            .addInterceptor { chain ->
                if (chain.request().url.host !in setOf("127.0.0.1", "localhost", "::1"))
                    throw java.io.IOException("Non-fixture host in Android test")
                chain.proceed(chain.request())
            }.build()
    }
}


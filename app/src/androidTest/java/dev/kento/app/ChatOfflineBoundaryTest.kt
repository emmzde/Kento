package dev.kento.app

import android.net.ConnectivityManager
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.data.settings.CATALOG_VERSION
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.Settings
import dev.kento.feature.chat.ChatViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

/** Only the AVD harness may switch radios. This journey observes their state and never changes them. */
class ChatOfflineBoundaryTest {
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private val ui = createAndroidComposeRule<MainActivity>()

    @get:Rule val fixture: TestRule = RuleChain.outerRule(TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                assumeTrue(InstrumentationRegistry.getArguments().getString("airplane") == "true")
                check(app.packageName == "dev.kento.app.qa")
                check(Build.HARDWARE in setOf("ranchu", "goldfish") || Build.PRODUCT.startsWith("sdk_"))
                val normal = app.keepRepliesAfterScreen
                app.keepRepliesAfterScreen = true
                try { base.evaluate() } finally { app.keepRepliesAfterScreen = normal }
            }
        }
    }).around(ui)

    @Test fun noNetworkKeepsTheDraftBeforeWritingOrSendingAnything() {
        val network = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val flight = android.provider.Settings.Global.AIRPLANE_MODE_ON
        assertEquals(1, android.provider.Settings.Global.getInt(app.contentResolver, flight))
        ui.waitUntil(20_000) { network.activeNetwork == null }
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value && vm.settings.value != null }
        assertSame(app.chatEngine.sending, vm.sending)
        val previous = runBlocking { app.settings.profiles.first() }
        val originalBase = app.apiBase
        val chat = java.util.UUID.randomUUID().toString()
        ui.runOnIdle { vm.select(chat) }
        assertEquals(chat, vm.activeId.value)
        val model = "offline-fixture"
        val profile = Settings(id = model, model = model, apiKey = "qa-only", promptClock = false,
            catalog = listOf(ModelOption(model)), catalogLoaded = true, catalogVersion = CATALOG_VERSION,
            catalogAt = System.currentTimeMillis())
        MockWebServer().use { server ->
            server.useHttps(app.serverTls.sslSocketFactory(), false)
            server.start()
            // The model keeps its remote origin for preflight; TestApp routes all actual traffic to loopback.
            app.apiBase = server.url("/v1").toString()
            try {
                runBlocking { app.settings.updateBook { ProfileBook(profiles = listOf(profile), activeId = profile.id) } }
                ui.waitUntil(15_000) { vm.settings.value?.model == model && vm.page.value.id == chat }
                val draft = "Save this draft offline"
                ui.onNodeWithContentDescription("Сообщение").performClick().performTextInput(draft)
                ui.onNodeWithContentDescription("Отправить").performClick()
                ui.waitUntil(5_000) { ui.onAllNodesWithText("Нет сети").fetchSemanticsNodes().isNotEmpty() }
                assertEquals(draft, vm.input.value)
                assertFalse(vm.sending.value)
                assertTrue(runBlocking { app.db.allMessages(chat).isEmpty() })
                assertTrue(runBlocking { app.database.ledger().forChat(chat).isEmpty() })
                assertEquals(0, server.requestCount)
            } finally {
                app.apiBase = originalBase
                runBlocking {
                    app.chatEngine.stop()
                    app.settings.updateBook { previous }
                    app.db.delete(chat)
                }
            }
        }
    }
}

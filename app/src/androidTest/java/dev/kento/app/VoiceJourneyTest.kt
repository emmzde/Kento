package dev.kento.app

import android.app.Activity
import android.app.Instrumentation
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.MediaStore
import android.service.quicksettings.TileService
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.widget.FrameLayout
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.Settings
import dev.kento.data.settings.SpeechEndpoint
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.CATALOG_VERSION
import dev.kento.data.tools.ToolLoop
import dev.kento.feature.chat.ChatViewModel
import dev.kento.feature.chat.runFixtureVoiceSession
import dev.kento.feature.chat.NewChatTile
import dev.kento.feature.chat.QuickEntry
import dev.kento.feature.chat.QuickWidget
import dev.kento.feature.chat.R as ChatR
import dev.kento.feature.chat.VoiceModeTile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise the real activity and PendingIntents without recording or launching the user's camera. */
class VoiceJourneyTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private lateinit var vm: ChatViewModel
    // Prepare a clean, network-free book before MainActivity can request a stale catalog.
    @get:Rule val fixture: TestRule = RuleChain.outerRule(object : ExternalResource() {
        private lateinit var previous: ProfileBook
        override fun before() {
            previous = runBlocking { app.settings.profiles.first() }
            runBlocking { app.settings.updateBook { ProfileBook() } }
        }
        override fun after() {
            runBlocking { app.settings.updateBook { previous } }
        }
    }).around(ui)

    @Before fun prepare() {
        vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value && vm.book.value != null }
    }

    private fun checkVoice() {
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Голосовой режим").fetchSemanticsNodes().isNotEmpty() }
        Assert.assertFalse(vm.voice.listening)
        ui.onNodeWithText("Слушаю…").assertDoesNotExist()
    }

    private fun shortcut(entry: QuickEntry) {
        val id = vm.activeId.value
        ui.runOnIdle { entry.pending(app).send() }
        ui.waitUntil(10_000) { vm.activeId.value != id }
    }

    private fun widgetButton(button: Int) {
        val id = vm.activeId.value
        ui.runOnIdle {
            val frame = FrameLayout(ui.activity)
            val views = QuickWidget().views(app).apply(ui.activity, frame)
            frame.addView(views)
            Assert.assertTrue(views.findViewById<View>(button).performClick())
        }
        ui.waitUntil(10_000) { vm.activeId.value != id }
    }

    @Test fun widgetNewAndVoiceUseTheAssignedDestinations() {
        widgetButton(ChatR.id.kento_new)
        ui.onNodeWithContentDescription("Сообщение").assertExists()
        widgetButton(ChatR.id.kento_voice)
        checkVoice()
    }

    @Test fun assistantDefaultsToANewChatAndHonorsVoicePreference() {
        @Suppress("DEPRECATION")
        val targets = app.packageManager.queryIntentActivities(Intent(Intent.ACTION_ASSIST).setPackage(app.packageName),
            PackageManager.MATCH_DEFAULT_ONLY)
        Assert.assertTrue(targets.any { it.activityInfo.name == MainActivity::class.java.name })
        shortcut(QuickEntry.ASSIST)
        ui.onNodeWithContentDescription("Сообщение").assertExists()
        runBlocking { app.settings.updateBook { it.copy(voice = it.voice.copy(assistantVoice = true)) } }
        ui.waitUntil(5_000) { vm.book.value?.voice?.assistantVoice == true }
        shortcut(QuickEntry.ASSIST)
        checkVoice()
    }

    @Test fun systemTilesUseDistinctPendingIntentsAndNeverOpenTheMicSilently() {
        @Suppress("DEPRECATION")
        val services = app.packageManager.queryIntentServices(Intent(TileService.ACTION_QS_TILE).setPackage(app.packageName), 0)
        val names = services.filter { it.serviceInfo.permission == "android.permission.BIND_QUICK_SETTINGS_TILE" }
            .map { it.serviceInfo.name }
        Assert.assertTrue(NewChatTile::class.java.name in names && VoiceModeTile::class.java.name in names)
        shortcut(QuickEntry.NEW)
        shortcut(QuickEntry.VOICE)
        checkVoice()
    }

    @Test fun widgetCameraOpensOnlyTheAndroidCaptureIntent() {
        @Suppress("DEPRECATION")
        val widget = app.packageManager.getReceiverInfo(ComponentName(app, QuickWidget::class.java), PackageManager.GET_META_DATA)
        Assert.assertTrue(widget.metaData.getInt(AppWidgetManager.META_DATA_APPWIDGET_PROVIDER) != 0)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(IntentFilter(MediaStore.ACTION_IMAGE_CAPTURE),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, Intent()), true)
        try {
            widgetButton(ChatR.id.kento_camera)
            ui.waitUntil(8_000) { monitor.hits == 1 }
            Assert.assertTrue(vm.attachments.value.none { it.chatId == vm.activeId.value })
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun holdingTheDictationButtonOpensVoiceMode() {
        ui.onNodeWithContentDescription("Включить микрофон").performTouchInput { longClick() }
        checkVoice()
    }

    @Test fun syntheticVoiceTurnTranscribesSendsReadsOfflineAndStops() {
        val model = "fixture-voice-chat"
        val previous = app.apiBase
        val oldId = vm.activeId.value
        MockWebServer().use { server ->
            val base = server.url("/v1").toString()
            app.apiBase = base
            ToolLoop.refuse(model)
            try {
                runBlocking {
                    // Install a new local test profile. Editing the URL of an existing connection
                    // must clear its credentials and catalog, which is covered in ConnectionJourneyTest.
                    val profile = Settings(model = model, apiKey = "fixture-only",
                        baseUrl = base, catalog = listOf(ModelOption(model, contextLength = 65536)),
                        catalogLoaded = true, catalogVersion = CATALOG_VERSION, catalogAt = System.currentTimeMillis())
                    app.settings.updateBook { ProfileBook(profiles = listOf(profile), activeId = profile.id) }
                }
                ui.runOnIdle { vm.newChat() }
                ui.waitUntil(15_000) {
                    vm.activeId.value != oldId && vm.page.value.id == vm.activeId.value &&
                        vm.settings.value?.model == model && vm.settings.value?.configured == true &&
                        vm.book.value?.active?.model == model
                }
                val book = requireNotNull(vm.book.value).copy(
                    speech = SpeechEndpoint(baseUrl = base, model = "fixture-stt", connectionId = "fixture-speech"))
                val phrase = "Synthetic voice input"
                server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("""{"text":"Synthetic voice input"}"""))
                val reply = "**" + QaPcmEngine.PHRASE + "**"
                server.enqueue(RefuselessSse.answer(reply))
                // 800 ms of synthetic PCM followed by enough silence to close one phrase.
                val frames = List(80) { index -> ShortArray(320) {
                    (if (index >= 40) 0 else if (it % 32 < 16) 9_000 else -9_000).toShort()
                } }
                runBlocking {
                    withTimeout(60_000) {
                        runFixtureVoiceSession(app, vm, book, frames) { text ->
                            Assert.assertEquals(QaPcmEngine.PHRASE, text)
                            withContext(Dispatchers.IO) { assertQaWave(app, text) }
                        }
                    }
                }
                val speech = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                Assert.assertEquals("/v1/audio/transcriptions", speech.path)
                Assert.assertTrue(speech.body.readUtf8().contains("RIFF"))
                val chat = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                Assert.assertTrue(chat.body.readUtf8().contains(phrase))
                Assert.assertEquals(2, server.requestCount)
                Assert.assertFalse(vm.sending.value)
                Assert.assertEquals(reply, vm.page.value.rows.first().text)
            } finally {
                app.apiBase = previous
                ToolLoop.refuse(model, refused = false)
                if (vm.activeId.value != oldId) runBlocking { app.db.delete(vm.activeId.value) }
            }
        }
    }

    @Test fun renderInstalledLauncherIconForFastlane() {
        val drawable = app.packageManager.getApplicationIcon(app.packageName)
        val image = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0, 0, image.width, image.height)
            drawable.draw(Canvas(image))
            File(app.filesDir, "fastlane-icon.png").outputStream().use {
                Assert.assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
    }

    @Test fun optionalOfflineTtsProducesAudioWithoutPlayingIt() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("voiceTts") == "true")
        val ready = CountDownLatch(1)
        var status = TextToSpeech.ERROR
        val engine = TextToSpeech(app) { status = it; ready.countDown() }
        val file = File.createTempFile("kento-test-", ".wav", app.cacheDir)
        try {
            Assume.assumeTrue("No system TTS", ready.await(15, TimeUnit.SECONDS) && status == TextToSpeech.SUCCESS)
            val local = engine.voices.orEmpty().firstOrNull {
                it.name != QaPcmEngine.VOICE && !it.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
            }
            Assume.assumeTrue("No installed offline voice", local != null)
            Assert.assertEquals(TextToSpeech.SUCCESS, engine.setVoice(local!!))
            val done = CountDownLatch(1)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { done.countDown() }
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onError(utteranceId: String?) = Unit
            })
            Assert.assertEquals(TextToSpeech.SUCCESS, engine.synthesizeToFile("Kento 123", null, file, "local-test"))
            Assert.assertTrue(done.await(15, TimeUnit.SECONDS) && file.length() > 44)
        } finally { engine.shutdown(); file.delete() }
    }
}

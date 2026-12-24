package dev.kento.app

import android.os.Bundle
import android.app.KeyguardManager
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.kento.core.ui.KentoTheme
import dev.kento.feature.chat.*
import dev.kento.feature.settings.*
import dev.kento.data.web.Research
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import dev.kento.core.text.tr
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

private enum class Screen { Chat, Settings, Dossier, Recents, Search }

class MainActivity : ComponentActivity() {
    private val services get() = application as KentoApp
    private val chat: ChatViewModel by viewModels { viewModelFactory {
        initializer { ChatViewModel(services.db, services.settings, services.api, createSavedStateHandle(), services.dictation, services.media, services.recovery,
            dev.kento.data.memory.ChatContext(services.db, services.database.memory(), services.api),
            Research(services.web),
            services::scheduleMemory, services.nameChat, services.chatEngine.takeIf { services.keepRepliesAfterScreen }) }
    } }
    private val editor: SettingsEditor by viewModels { viewModelFactory {
        initializer { SettingsEditor(services.settings, services.api, services.database.memory(), services.web,
            services::scheduleMemory,
            dev.kento.data.backup.Backup(services.database, services.media, services.settings)) }
    } }

    /** A chat a "ready" notification asked to open; the chat screen picks it up. */
    private val opening = mutableStateOf<String?>(null)
    private val quick = mutableStateOf<QuickEntry?>(null)
    private val shared = mutableStateOf<Intent?>(null)
    private val gate = AppGate(this)

    private fun accept(intent: Intent?) {
        if (intent == null) return
        shared.value = intent.takeIf { it.action == Intent.ACTION_SEND || it.action == Intent.ACTION_SEND_MULTIPLE }
        quick.value = QuickEntry.from(intent)
        opening.value = if (shared.value == null && quick.value == null)
            runCatching { intent.getStringExtra(ChatEngine.OPEN_CHAT) }.getOrNull() else null
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        accept(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gate.start(services.settings)
        if (savedInstanceState == null) accept(intent)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        setContent {
            var screen by rememberSaveable { mutableStateOf(Screen.Chat) }
            var start by rememberSaveable { mutableStateOf(SettingsStart.List) }
            val states = rememberSaveableStateHolder()
            val ready by chat.ready.collectAsState()
            val home = { screen = Screen.Chat }
            val routes = remember { ChatRoutes(
                settings = { start = SettingsStart.List; screen = Screen.Settings },
                dossier = { screen = Screen.Dossier },
                recents = { search -> screen = if (search) Screen.Search else Screen.Recents },
                connection = { start = SettingsStart.Connection; screen = Screen.Settings },
                spending = { start = SettingsStart.Spending; screen = Screen.Settings }
            ) }
            var welcome by rememberSaveable { mutableStateOf(services.showWelcome && !welcomed(this@MainActivity)) }
            KentoTheme { Surface(color = Color.Black) { gate.Content {
                if (welcome) { Welcome { welcome = false }; return@Content }
                val target by opening
                LaunchedEffect(target, ready) {
                    val id = target ?: return@LaunchedEffect
                    if (!ready) return@LaunchedEffect
                    screen = Screen.Chat
                    chat.select(id)
                    opening.value = null
                }
                QuickEntryEffect(quick.value, chat, onChat = home, consumed = { quick.value = null })
                shared.value?.let { ShareEntry(it, home) }
                // After the welcome the chat rises out of the black instead of cutting in.
                val entry = remember { Animatable(0f) }
                LaunchedEffect(Unit) { entry.animateTo(1f, tween(520, easing = EaseOutCubic)) }
                AnimatedContent(screen, androidx.compose.ui.Modifier.graphicsLayer { alpha = entry.value }, label = "screen", transitionSpec = {
                    // Deeper screens rise in from a little to the right; going home the chat settles back underneath.
                    val forward = targetState != Screen.Chat
                    if (targetState == Screen.Settings || initialState == Screen.Settings) settingsTransition(forward)
                    else (if (forward) {
                        (fadeIn(tween(230, 40)) + slideInHorizontally(tween(340, easing = EaseOutCubic)) { it / 9 }) togetherWith
                            fadeOut(tween(180))
                    } else {
                        (fadeIn(tween(240)) + scaleIn(tween(320, easing = EaseOutCubic), initialScale = .985f)) togetherWith
                            (fadeOut(tween(170)) + slideOutHorizontally(tween(280, easing = EaseInCubic)) { it / 9 })
                    }).apply { targetContentZIndex = if (forward) 1f else -1f }
                }) { target ->
                    states.SaveableStateProvider(if (target == Screen.Settings) target.name + start.name else target.name) {
                        when (target) {
                            Screen.Chat -> ChatScreen(chat, routes)
                            Screen.Settings -> SettingsScreen(editor, home, start)
                            Screen.Dossier -> DossierScreen(editor.memory, home)
                            Screen.Recents, Screen.Search -> RecentsScreen(chat, target == Screen.Search, home)
                        }
                    }
                }
                SearchVerificationDialog(services.searchBrowser, chat::stop)
            } } }
        }
    }

    @Composable
    private fun ShareEntry(intent: Intent, home: () -> Unit) {
        var decision by remember(intent) { mutableStateOf<Boolean?>(null) }
        LaunchedEffect(intent, decision) {
            if (decision == false) return@LaunchedEffect
            combine(chat.ready, chat.sending, chat.importing) { ready, busy, importing -> ready && !busy && !importing }.first { it }
            val guard = getSystemService(KeyguardManager::class.java)
            while (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || guard.isDeviceLocked) delay(160)
            if (chat.input.value.isNotBlank() && decision == null) { decision = false; return@LaunchedEffect }
            home()
            importShared(chat, intent)
            if (shared.value === intent) shared.value = null
        }
        if (decision == false) AlertDialog(onDismissRequest = { shared.value = null },
            title = { Text(tr("Открыть новый чат?")) },
            text = { Text(tr("Неотправленный текст в текущем чате будет потерян.")) },
            confirmButton = { TextButton({ decision = true }) { Text(tr("Новый чат")) } },
            dismissButton = { TextButton({ shared.value = null }) { Text(tr("Отмена")) } })
    }
}

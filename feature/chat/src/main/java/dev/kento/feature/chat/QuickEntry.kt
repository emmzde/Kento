package dev.kento.feature.chat

import android.app.KeyguardManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.Panel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** A launch destination only. Never accept text, an audio URL or assistant extras as a command. */
enum class QuickEntry(val action: String) {
    NEW("dev.kento.app.action.NEW_CHAT"),
    VOICE("dev.kento.app.action.VOICE"),
    CAMERA("dev.kento.app.action.CAMERA"),
    ASSIST(Intent.ACTION_ASSIST);

    companion object {
        fun from(intent: Intent?): QuickEntry? = entries.firstOrNull { it.action == intent?.action }
    }

    fun intent(context: Context): Intent = Intent(action).apply {
        component = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)?.component)
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    }

    fun pending(context: Context): PendingIntent = PendingIntent.getActivity(context, ordinal, intent(context),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

abstract class QuickTile(private val entry: QuickEntry) : TileService() {
    final override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { openEntry() } else openEntry()
    }

    private fun openEntry() {
        // AndroidX opens the explicit Intent through API 33, its immutable PendingIntent on 34+.
        val destination = PendingIntentActivityWrapper(this, entry.ordinal, entry.intent(this),
            PendingIntent.FLAG_UPDATE_CURRENT, /* isMutable = */ false)
        TileServiceCompat.startActivityAndCollapse(this, destination)
    }
}

class NewChatTile : QuickTile(QuickEntry.NEW)
class VoiceModeTile : QuickTile(QuickEntry.VOICE)

class QuickWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, views(context))
    }

    // RemoteViews uses system fonts and a static shape instead of the in-app glass shader.
    fun views(context: Context) = RemoteViews(context.packageName, R.layout.kento_widget).apply {
        setOnClickPendingIntent(R.id.kento_new, QuickEntry.NEW.pending(context))
        setOnClickPendingIntent(R.id.kento_voice, QuickEntry.VOICE.pending(context))
        setOnClickPendingIntent(R.id.kento_camera, QuickEntry.CAMERA.pending(context))
    }
}

/** Host only inside the unlocked part of the activity. Pending shortcuts never start audio capture. */
@Composable
fun QuickEntryEffect(entry: QuickEntry?, vm: ChatViewModel, onChat: () -> Unit, consumed: () -> Unit) {
    if (entry == null) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val keyguard = LocalContext.current.getSystemService(KeyguardManager::class.java)
    val ready by vm.ready.collectAsStateWithLifecycle()
    val book by vm.book.collectAsStateWithLifecycle()
    val busy by vm.sending.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val hasDraft by remember(vm) { vm.input.map { it.isNotBlank() }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = null)
    var unlocked by remember(entry) { mutableStateOf(false) }
    LaunchedEffect(entry, ready, book) {
        if (!ready || book == null) return@LaunchedEffect
        while (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || keyguard.isDeviceLocked) delay(160)
        unlocked = true
    }
    if (!unlocked || hasDraft == null) return
    fun enter() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || keyguard.isDeviceLocked) return
        consumed()
        onChat()
        if (busy || importing || vm.voice.listening || vm.voice.finishing) {
            vm.problem.value = tr("Завершите текущее действие и попробуйте ещё раз.")
            return
        }
        vm.newChat()
        vm.voice.entry = if (entry == QuickEntry.ASSIST) {
            if (book?.voice?.assistantVoice == true) QuickEntry.VOICE else QuickEntry.NEW
        } else entry
    }
    // A shortcut must not silently discard the message the user was writing.
    if (hasDraft == true && !busy && !importing && !vm.voice.listening && !vm.voice.finishing) {
        AlertDialog(onDismissRequest = consumed, containerColor = Panel,
            title = { Text(tr("Открыть новый чат?")) },
            text = { Text(tr("Неотправленный текст в текущем чате будет потерян.")) },
            confirmButton = { TextButton(onClick = ::enter) { Text(tr("Новый чат")) } },
            dismissButton = { TextButton(onClick = consumed) { Text(tr("Отмена")) } })
    } else LaunchedEffect(entry) { enter() }
}

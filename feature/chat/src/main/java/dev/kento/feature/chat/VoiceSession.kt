package dev.kento.feature.chat

import android.content.Context
import dev.kento.core.text.tr
import dev.kento.data.media.RealtimeSpeech
import dev.kento.data.media.VoiceEvent
import dev.kento.data.net.ProviderIssue
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

internal enum class VoiceStage { CONNECTING, LISTENING, RECOGNIZING, THINKING, READING }

/** Keep the voice exchange in the current branch; billing for a temporary conversation must stay anonymous. */
internal fun ChatViewModel.voiceChat(): String =
    conversation.value?.takeIf { it.id == activeId.value && !it.temporary }?.id.orEmpty()

internal class VoiceSession(
    private val context: Context, private val vm: ChatViewModel, private val book: ProfileBook,
    private val device: VoiceDevice = AndroidVoiceDevice
) {
    val stage = MutableStateFlow(VoiceStage.CONNECTING)
    val caption = MutableStateFlow("")
    val acousticEcho = MutableStateFlow<Boolean?>(null)
    private val chat = vm.activeId.value
    private var playing: Job? = null
    val live = book.forRole("voice")

    suspend fun run() {
        if (live != null && !live.configured) throw ProviderIssue(tr("Подключите провайдера"))
        if (live == null) universal() else realtime(live)
    }

    fun interrupt() {
        if (live == null && stage.value == VoiceStage.READING) {
            playing?.cancel()
            stage.value = VoiceStage.LISTENING
        }
    }

    private suspend fun universal() = coroutineScope {
        if (vm.settings.value?.model.isNullOrBlank()) throw ProviderIssue(tr("Выберите модель чата в настройках."))
        if (vm.settings.value?.configured != true) throw ProviderIssue(tr("Подключите провайдера"))
        val speech = book.speech
        if (!speech.configured && !hasLocalVoiceInput(context)) throw ProviderIssue(
            tr("Скачайте модель Whisper или настройте распознавание речи."))
        val input = Channel<VoiceDetector.Event>(4)
        val detector = VoiceDetector()
        stage.value = VoiceStage.LISTENING
        launch {
            device.capture(16_000) { samples, aec ->
                acousticEcho.value = aec
                val current = stage.value
                val reading = current == VoiceStage.READING
                // Some OEMs do not provide AEC. Don't transcribe Kento's own reply on these devices.
                if (current != VoiceStage.LISTENING && !(reading && aec)) detector.reset()
                else detector.push(samples, reading)?.let { event ->
                    if (event is VoiceDetector.Event.Phrase) stage.value = VoiceStage.RECOGNIZING
                    if (!input.trySend(event).isSuccess)
                        throw ProviderIssue(tr("Распознавание не успевает за диктовкой. Сделайте паузу."))
                }
            }
        }
        for (event in input) when (event) {
            VoiceDetector.Event.Started -> {
                playing?.cancelAndJoin()
                if (stage.value == VoiceStage.READING) stage.value = VoiceStage.LISTENING
                caption.value = ""
            }
            is VoiceDetector.Event.Phrase -> {
                val words = recognizeTurn(context, event.samples, speech, vm.voiceChat()).trim()
                if (words.isBlank()) {
                    stage.value = VoiceStage.LISTENING
                    continue
                }
                caption.value = words
                stage.value = VoiceStage.THINKING
                val answer = ask(words)
                caption.value = answer.take(350)
                stage.value = VoiceStage.READING
                playing = launch {
                    readResponse(context, answer, book, vm.voiceChat(), allowSilence = true, device = device)
                    // The last spoken syllable may still reach the microphone after Android signals completion.
                    delay(280)
                    stage.value = VoiceStage.LISTENING
                }
            }
        }
    }

    private suspend fun ask(words: String): String {
        if (vm.activeId.value != chat || !vm.ready.value || vm.sending.value || vm.importing.value ||
            vm.input.value.isNotBlank() || vm.editing.value != 0L || vm.imageMode.value ||
            vm.attachments.value.any { it.chatId == chat && it.messageId == null }) {
            throw ProviderIssue(tr("Сначала отправьте или уберите черновик."))
        }
        val previous = vm.page.value.rows.firstOrNull()?.id ?: 0L
        vm.problem.value = null
        vm.input.value = words
        vm.send()
        try {
            vm.sending.first { !it }
        } catch (cancelled: CancellationException) {
            // The chat generation uses a longer-lived scope. Stop only our own pending turn on exit.
            if (vm.activeId.value == chat && vm.sending.value) vm.stop()
            throw cancelled
        }
        vm.problem.value?.let { throw ProviderIssue(it) }
        val page = withTimeoutOrNull(8_000) {
            vm.page.first { page ->
                val latest = page.rows.firstOrNull()
                page.id == chat && latest != null && latest.id > previous &&
                    latest.role == "assistant" && latest.state != "active"
            }
        }
        val reply = page?.rows?.firstOrNull()
        if (reply == null || reply.state != "done" || reply.text.isBlank())
            throw ProviderIssue(reply?.issue?.takeIf { it.isNotBlank() } ?: tr("Ответ не получен"))
        return reply.text
    }

    /** Native Live/Realtime uses a separate, ephemeral audio conversation and never replays private chat history. */
    private suspend fun realtime(connection: Settings) {
        RealtimeSpeech().run(connection, book.voice.realtimeVoice, vm.voiceChat()) { link ->
            coroutineScope {
                stage.value = VoiceStage.LISTENING
                launch {
                    device.capture(link.sampleRate) { frame, aec ->
                        acousticEcho.value = aec
                        link.send(frame.littleEndianBytes())
                    }
                }
                var output: LiveAudio? = null
                var lastItem = ""
                var lastPart = 0
                var fresh = true
                var interrupted = ""
                while (isActive) {
                    when (val event = link.receive()) {
                        VoiceEvent.Ready -> Unit
                        VoiceEvent.Interrupted -> {
                            val player = output
                            if (player != null && !player.finished) {
                                val ms = player.playedMs
                                player.stop()
                                interrupted = lastItem
                                link.truncate(lastItem, lastPart, ms)
                            }
                            output = null
                            stage.value = VoiceStage.LISTENING
                            caption.value = ""
                            fresh = true
                        }
                        is VoiceEvent.Samples -> {
                            if (interrupted.isNotBlank() && event.item == interrupted) continue
                            val current = output
                            if (current == null || current.finished || current.finalized) {
                                current?.finish()
                                stage.value = VoiceStage.READING
                                output = LiveAudio(this) { stage.value = VoiceStage.LISTENING }
                            }
                            lastItem = event.item
                            lastPart = event.part
                            output?.write(event.pcm)
                        }
                        is VoiceEvent.Transcript -> {
                            caption.value = ((if (fresh) "" else caption.value) + event.text).takeLast(350)
                            fresh = false
                        }
                        is VoiceEvent.TurnEnd -> {
                            output?.end()
                            fresh = true
                        }
                    }
                }
            }
        }
    }
}

/** A separate bounded playback queue lets the socket process interruption events ahead of buffered speech. */
private class LiveAudio(scope: CoroutineScope, done: () -> Unit) {
    private val samples = Channel<ByteArray>(1_024)
    @Volatile private var player: PcmSpeaker? = null
    var finalized = false
        private set
    private val task = scope.launch {
        withContext(Dispatchers.IO) {
            PcmSpeaker().use { speaker ->
                player = speaker
                for (packet in samples) speaker.write(packet)
                speaker.drain()
            }
        }
        done()
    }
    val playedMs get() = player?.playedMs ?: 0
    val finished get() = task.isCompleted
    fun write(audio: ByteArray) {
        for (offset in audio.indices step 8_192) {
            if (!samples.trySend(audio.copyOfRange(offset, minOf(audio.size, offset + 8_192))).isSuccess)
                throw ProviderIssue(tr("Не удалось воспроизвести звук."))
        }
    }
    fun end() { finalized = true; samples.close() }
    suspend fun finish() { end(); task.join() }
    suspend fun stop() { task.cancelAndJoin(); samples.cancel() }
}

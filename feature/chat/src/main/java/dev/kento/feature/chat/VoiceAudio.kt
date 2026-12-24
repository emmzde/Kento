package dev.kento.feature.chat

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import dev.kento.core.text.tr
import dev.kento.data.media.SpeechOutput
import dev.kento.data.net.ProviderIssue
import dev.kento.data.settings.ProfileBook
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

private val speechAttributes: AudioAttributes get() = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

/** Device boundary. The detector, recognition, chat turn and text formatting stay independent of hardware. */
internal interface VoiceDevice {
    suspend fun capture(rate: Int, frame: (ShortArray, Boolean) -> Unit)
    suspend fun synthesize(context: Context, text: String)
}

internal object AndroidVoiceDevice : VoiceDevice {
    override suspend fun capture(rate: Int, frame: (ShortArray, Boolean) -> Unit) = captureSpeech(rate, frame)
    override suspend fun synthesize(context: Context, text: String) = readOffline(context, text)
}

/** Unlike long-form dictation, a voice call can record only while its sheet is in the foreground. */
@SuppressLint("MissingPermission") // VoiceOverlay requests RECORD_AUDIO and stops on pause.
internal suspend fun captureSpeech(rate: Int, frame: (ShortArray, Boolean) -> Unit) = withContext(Dispatchers.IO) {
    val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    if (minimum <= 0) throw ProviderIssue(tr("Не удалось получить звук с микрофона"))
    val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, rate / 2))
    var echo: AcousticEchoCanceler? = null
    var noise: NoiseSuppressor? = null
    try {
        if (recorder.state != AudioRecord.STATE_INITIALIZED) throw ProviderIssue(tr("Не удалось получить звук с микрофона"))
        echo = runCatching { AcousticEchoCanceler.create(recorder.audioSessionId) }.getOrNull()
        noise = runCatching { NoiseSuppressor.create(recorder.audioSessionId) }.getOrNull()
        runCatching { echo?.enabled = true; noise?.enabled = true }
        val canInterrupt = runCatching { echo?.enabled == true }.getOrDefault(false)
        val pcm = ShortArray(rate / 50)
        recorder.startRecording()
        while (isActive) {
            val count = recorder.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
            ensureActive()
            if (count <= 0) throw ProviderIssue(tr("Не удалось получить звук с микрофона"))
            frame(if (count == pcm.size) pcm else pcm.copyOf(count), canInterrupt)
        }
    } finally {
        runCatching { recorder.stop() }
        echo?.release()
        noise?.release()
        recorder.release()
    }
}

internal fun ShortArray.littleEndianBytes(): ByteArray {
    val buffer = ByteBuffer.allocate(size * 2).order(ByteOrder.LITTLE_ENDIAN)
    buffer.asShortBuffer().put(this)
    return buffer.array()
}

/** Raw mono 24kHz PCM. Nonblocking writes keep barge-in responsive even if a Bluetooth sink stalls. */
internal class PcmSpeaker : AutoCloseable {
    private val minimum = AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4_800)
    private val track = AudioTrack.Builder().setAudioAttributes(speechAttributes)
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setSampleRate(24_000).build())
        .setBufferSizeInBytes(minimum).setTransferMode(AudioTrack.MODE_STREAM).build()
    private var frames = 0
    val playedMs: Int get() = runCatching { (track.playbackHeadPosition / 24).coerceAtLeast(0) }.getOrDefault(0)

    suspend fun write(pcm: ByteArray) {
        if (frames == 0) track.play()
        var pos = 0
        var stalls = 0
        while (pos < pcm.size) {
            currentCoroutineContext().ensureActive()
            val count = track.write(pcm, pos, pcm.size - pos, AudioTrack.WRITE_NON_BLOCKING)
            if (count < 0 || stalls > 1_000) throw ProviderIssue(tr("Не удалось воспроизвести звук."))
            if (count == 0) { delay(5); stalls++ } else { pos += count; stalls = 0 }
        }
        frames += pos / 2
    }

    suspend fun drain() {
        val last = frames
        if (last == 0) return
        // A short final response may be shorter than Android's minimum playback threshold.
        if (last * 2 < minimum) write(ByteArray(minimum - last * 2))
        if (withTimeoutOrNull(5_000) {
            while (track.playbackHeadPosition < last) delay(10)
            true
        } == null) throw ProviderIssue(tr("Не удалось воспроизвести звук."))
    }

    override fun close() {
        runCatching { track.pause(); track.flush() }
        track.release()
    }
}

internal suspend fun readResponse(context: Context, raw: String, book: ProfileBook, chat: String,
    allowSilence: Boolean = false, device: VoiceDevice = AndroidVoiceDevice) {
    val prose = withContext(Dispatchers.Default) { SpeechText.prepare(raw) }
    if (prose.isBlank() && allowSilence) return // A code-only answer need not end a voice conversation.
    if (prose.isBlank()) throw ProviderIssue(tr("В ответе нет текста для озвучки."))
    val cloud = book.forRole("tts")
    if (cloud == null) device.synthesize(context, prose)
    else withContext(Dispatchers.IO) {
        if (!cloud.configured) throw ProviderIssue(tr("Подключите провайдера"))
        val api = SpeechOutput()
        PcmSpeaker().use { player ->
            for (part in SpeechText.parts(prose)) {
                api.read(cloud, part, book.voice.speechVoice, chat, player::write)
            }
            player.drain()
        }
    }
}

/** Do not silently send text to a network-only system voice when the user selected offline playback. */
private suspend fun readOffline(context: Context, text: String) = withContext(Dispatchers.Main.immediate) {
    val ready = CompletableDeferred<Int>()
    val tts = TextToSpeech(context.applicationContext) { ready.complete(it) }
    fun missing(): Nothing = throw ProviderIssue(tr("Установите офлайн-голос для этого языка в настройках Android."))
    try {
        if (withTimeoutOrNull(12_000) { ready.await() } != TextToSpeech.SUCCESS) missing()
        val ru = text.count { it in 'А'..'я' || it == 'Ё' || it == 'ё' }
        val en = text.count { it in 'A'..'Z' || it in 'a'..'z' }
        val locale = when {
            ru > en -> Locale.forLanguageTag("ru-RU")
            en > 0 -> Locale.ENGLISH
            else -> Locale.getDefault()
        }
        val local = tts.voices.orEmpty().filter { voice ->
            !voice.isNetworkConnectionRequired && voice.locale.language == locale.language &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty()
        }.maxByOrNull { it.quality } ?: missing()
        if (tts.setVoice(local) != TextToSpeech.SUCCESS) missing()
        tts.setAudioAttributes(speechAttributes)
        for ((index, part) in SpeechText.parts(text, minOf(TextToSpeech.getMaxSpeechInputLength(), 3800)).withIndex()) {
            currentCoroutineContext().ensureActive()
            val id = "kento-read-$index"
            val finished = CompletableDeferred<Boolean>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { if (utteranceId == id) finished.complete(true) }
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onError(utteranceId: String?) { if (utteranceId == id) finished.complete(false) }
                override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == id) finished.complete(false) }
                override fun onStop(utteranceId: String?, interrupted: Boolean) { if (utteranceId == id) finished.complete(false) }
            })
            if (tts.speak(part, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.ERROR ||
                withTimeoutOrNull(30_000L + part.length * 250L) { finished.await() } != true) {
                throw ProviderIssue(tr("Не удалось воспроизвести звук."))
            }
        }
    } finally {
        tts.stop()
        tts.shutdown()
    }
}

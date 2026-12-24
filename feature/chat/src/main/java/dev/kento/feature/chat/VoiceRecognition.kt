package dev.kento.feature.chat

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import dev.kento.core.text.I18n
import dev.kento.core.text.tr
import dev.kento.data.media.OfflineSpeech
import dev.kento.data.media.SpeechApi
import dev.kento.data.media.SpeechModel
import dev.kento.data.net.ProviderIssue
import dev.kento.data.settings.SpeechEndpoint
import kotlinx.coroutines.*

internal fun hasLocalVoiceInput(context: Context) = SpeechModel.ready(context) ||
    Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

internal suspend fun recognizeTurn(context: Context, samples: FloatArray, endpoint: SpeechEndpoint, chat: String): String {
    if (endpoint.configured) return SpeechApi().transcribe(endpoint, samples, chat = chat)
    if (SpeechModel.ready(context)) return OfflineSpeech.recognize(context, samples)
    if (Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
        return recognizeOnDevice(context, samples)
    throw ProviderIssue(tr("Скачайте модель Whisper или настройте распознавание речи."))
}

/** API 33 supports feeding a captured phrase to the local recognition service without opening a second mic. */
@RequiresApi(33)
private suspend fun recognizeOnDevice(context: Context, samples: FloatArray): String =
    withContext(Dispatchers.Main.immediate) {
        val result = CompletableDeferred<String>()
        val engine = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        val pipe = ParcelFileDescriptor.createPipe()
        val input = pipe[0]
        val output = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        try {
            engine.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    result.complete(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
                }
                override fun onError(error: Int) {
                    result.completeExceptionally(ProviderIssue(tr("Android не распознал речь. Попробуйте модель Whisper.")))
                }
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            engine.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (I18n.english) "en-US" else "ru-RU")
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, input)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            })
            launch(Dispatchers.IO) {
                try {
                    output.use { out -> out.write(ShortArray(samples.size) { (samples[it] * 32767f).toInt().toShort() }
                        .littleEndianBytes()) }
                } catch (_: java.io.IOException) { /* Recognizer can close the pipe once it has a result. */ }
            }
            withTimeoutOrNull(25_000) { result.await() }
                ?: throw ProviderIssue(tr("Android не распознал речь. Попробуйте модель Whisper."))
        } finally {
            engine.destroy()
            input.close()
            runCatching { output.close() }
        }
    }

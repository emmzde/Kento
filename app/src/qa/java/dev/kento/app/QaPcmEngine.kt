package dev.kento.app

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Framework test fixture, not a real voice. Delivers deterministic PCM to a file, never to speakers. */
class QaPcmEngine : TextToSpeechService() {
    override fun onGetLanguage() = arrayOf("eng", "USA", "")

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?) =
        when {
            lang != "eng" && lang != "en" -> TextToSpeech.LANG_NOT_SUPPORTED
            country == "USA" || country == "US" -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            else -> TextToSpeech.LANG_AVAILABLE
        }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?) =
        onIsLanguageAvailable(lang, country, variant)

    override fun onGetVoices() = mutableListOf(Voice(VOICE, Locale.US, Voice.QUALITY_NORMAL,
        Voice.LATENCY_NORMAL, false, emptySet()))

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?) = VOICE
    override fun onIsValidVoiceName(voiceName: String?) =
        if (voiceName == VOICE) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    override fun onLoadVoice(voiceName: String?) = onIsValidVoiceName(voiceName)
    override fun onStop() = Unit

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        if (request.voiceName != VOICE || request.charSequenceText.toString() != PHRASE) {
            callback.error()
            callback.done()
            return
        }
        if (callback.start(16_000, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) return
        for (index in 0 until BLOCKS) {
            val data = frame(index)
            if (callback.audioAvailable(data, 0, data.size) != TextToSpeech.SUCCESS) break
        }
        callback.done()
    }

    companion object {
        const val VOICE = "kento-fixture-offline"
        const val PHRASE = "Kento test 123"
        const val BLOCKS = 10
        fun frame(index: Int): ByteArray =
            ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(320) { sample -> putShort((index * 320 + sample - 1600).toShort()) }
            }.array()
    }
}

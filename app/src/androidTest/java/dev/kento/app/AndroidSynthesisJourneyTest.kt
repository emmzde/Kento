package dev.kento.app

import android.content.ComponentName
import android.content.pm.PackageManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real TextToSpeech binder and WAV callbacks, with a QA test engine instead of a device voice. */
class AndroidSynthesisJourneyTest {
    @Test fun explicitOfflineEngineWritesOrderedPcmThroughAndroidWithoutPlayback() {
        assertQaWave(ApplicationProvider.getApplicationContext(), QaPcmEngine.PHRASE)
    }
}

internal fun assertQaWave(app: TestApp, text: String) {
    check(app.packageName.endsWith(".qa"))
    val pm = app.packageManager
    val component = ComponentName(app, QaPcmEngine::class.java)
    val before = pm.getComponentEnabledSetting(component)
    val destination = File.createTempFile("test-tts-", ".wav", app.cacheDir)
    try {
        pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        val ready = CountDownLatch(1)
        var result = TextToSpeech.ERROR
        val client = TextToSpeech(app, { result = it; ready.countDown() }, app.packageName)
        try {
            assertTrue("No TTS initialization callback", ready.await(15, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, result)
            // Never issue synthesis if Android fell back to a different, possibly networked engine.
            val voice = client.voices.orEmpty().single { it.name == QaPcmEngine.VOICE }
            assertFalse(voice.isNetworkConnectionRequired)
            assertEquals(TextToSpeech.SUCCESS, client.setVoice(voice))
            val done = CountDownLatch(1)
            var started = false
            var completed = false
            val id = "kento-synthetic-wav"
            client.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) { if (utteranceId == id) started = true }
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == id) { completed = true; done.countDown() }
                }
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onError(utteranceId: String?) { done.countDown() }
            })
            assertEquals(TextToSpeech.SUCCESS, client.synthesizeToFile(text, null, destination, id))
            assertTrue("Synthesis never completed", done.await(15, TimeUnit.SECONDS))
            assertTrue(started && completed)
            val bytes = destination.readBytes()
            val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
            assertEquals(1, wav.getShort(22).toInt())
            assertEquals(16_000, wav.getInt(24))
            assertEquals(16, wav.getShort(34).toInt())
            val expected = (0 until QaPcmEngine.BLOCKS).fold(byteArrayOf()) { pcm, i -> pcm + QaPcmEngine.frame(i) }
            assertEquals(expected.size, wav.getInt(40))
            assertArrayEquals(expected, bytes.copyOfRange(44, bytes.size))
        } finally { client.shutdown() }
    } finally {
        pm.setComponentEnabledSetting(component, before, PackageManager.DONT_KILL_APP)
        destination.delete()
    }
    assertEquals(before, pm.getComponentEnabledSetting(component))
}

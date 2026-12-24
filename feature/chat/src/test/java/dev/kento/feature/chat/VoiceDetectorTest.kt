package dev.kento.feature.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceDetectorTest {
    private val speech = ShortArray(320) { if (it % 2 == 0) 5000 else -5000 }
    private val quiet = ShortArray(320)
    private val detector = VoiceDetector()

    @Test fun ignoresBriefNoiseThenCapturesOneCompletePhrase() {
        repeat(3) { assertNull(detector.push(speech, false)) }
        repeat(33) { assertNull(detector.push(quiet, false)) }
        repeat(3) { assertNull(detector.push(speech, false)) }
        assertSame(VoiceDetector.Event.Started, detector.push(speech, false))
        repeat(20) { detector.push(speech, false) }
        repeat(34) { assertNull(detector.push(quiet, false)) }
        val phrase = detector.push(quiet, false) as VoiceDetector.Event.Phrase
        assertEquals((12 + 20 + 10) * 320, phrase.samples.size)
        assertTrue(phrase.samples.any { it < -.1f })
        repeat(40) { assertNull(detector.push(quiet, false)) }
    }

    @Test fun interruptRequiresSustainedSpeechNotPlaybackLeakage() {
        repeat(100) { assertNull(detector.push(ShortArray(320) { 400 }, true)) }
        repeat(6) { assertNull(detector.push(speech, true)) }
        assertSame(VoiceDetector.Event.Started, detector.push(speech, true))
        detector.reset()
        repeat(40) { assertNull(detector.push(quiet, false)) }
    }

    @Test fun boundsContinuousSpeech() {
        val frames = (0 until 1400).mapNotNull { detector.push(speech, false) }
        assertEquals(2, frames.size)
        assertEquals(448_000, (frames.last() as VoiceDetector.Event.Phrase).samples.size)
    }
}

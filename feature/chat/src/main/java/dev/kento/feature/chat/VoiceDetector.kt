package dev.kento.feature.chat

import kotlin.math.sqrt

/** 20 ms, mono PCM16 at 16 kHz. A short pre-roll keeps consonants before the attack threshold. */
internal class VoiceDetector {
    sealed interface Event {
        data object Started : Event
        data class Phrase(val samples: FloatArray) : Event
    }

    private val frames = FloatArray(16_000 * 28)
    private val preRoll = ArrayDeque<ShortArray>()
    private var used = 0
    private var attack = 0
    private var silent = 0
    private var noise = .002

    fun reset() {
        preRoll.clear()
        used = 0
        attack = 0
        silent = 0
    }

    fun push(pcm: ShortArray, speakerOn: Boolean): Event? {
        if (pcm.isEmpty()) return null
        val level = sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size) / 32768
        val active = level > maxOf(if (speakerOn) .025 else .008, noise * 3.5)
        if (used == 0) {
            if (!active && !speakerOn) noise = (noise * .97 + level * .03).coerceIn(.001, .018)
            preRoll.addLast(pcm.copyOf())
            if (preRoll.size > 12) preRoll.removeFirst()
            attack = if (active) attack + pcm.size else 0
            if (attack < if (speakerOn) 2_240 else 1_280) return null
            while (preRoll.isNotEmpty()) append(preRoll.removeFirst())
            return Event.Started
        }
        append(pcm)
        silent = if (active) 0 else silent + pcm.size
        if (silent < 11_200 && used < frames.size) return null
        val end = (used - (silent - 3_200).coerceAtLeast(0)).coerceAtLeast(0)
        val result = Event.Phrase(frames.copyOf(end))
        reset()
        return result
    }

    private fun append(pcm: ShortArray) {
        for (sample in pcm) {
            if (used == frames.size) break
            frames[used++] = sample / 32768f
        }
    }
}

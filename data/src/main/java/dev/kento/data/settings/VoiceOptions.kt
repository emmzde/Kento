package dev.kento.data.settings

import kotlinx.serialization.Serializable

/** Connection, key and model live in the selected role. Voice preferences never carry a second copy of a key. */
@Serializable
data class VoiceOptions(
    val assistantVoice: Boolean = false,
    /** Blank means the service's default; device TTS always selects a downloaded voice. */
    val speechVoice: String = "",
    val realtimeVoice: String = ""
)

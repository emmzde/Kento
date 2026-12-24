package dev.kento.feature.chat

import android.content.Context
import dev.kento.data.settings.ProfileBook
import kotlinx.coroutines.*

/** Debug bridge to the real foreground voice session, with no microphone or speaker access. */
suspend fun runFixtureVoiceSession(context: Context, vm: ChatViewModel, book: ProfileBook,
    frames: List<ShortArray>, write: suspend (String) -> Unit) = withContext(Dispatchers.Main.immediate) {
    require(book.forRole("voice") == null && book.forRole("tts") == null)
    require(book.speech.configured && frames.isNotEmpty())
    val finished = CompletableDeferred<Unit>()
    lateinit var session: VoiceSession
    val device = object : VoiceDevice {
        override suspend fun capture(rate: Int, frame: (ShortArray, Boolean) -> Unit) {
            check(rate == 16_000)
            frames.forEach { frame(it, false) }
            awaitCancellation()
        }
        override suspend fun synthesize(context: Context, text: String) {
            check(session.stage.value == VoiceStage.READING)
            write(text)
            finished.complete(Unit)
        }
    }
    session = VoiceSession(context, vm, book, device)
    val job = launch { session.run() }
    try {
        finished.await()
    } finally { job.cancelAndJoin() }
}

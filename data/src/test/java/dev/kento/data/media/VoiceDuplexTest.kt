package dev.kento.data.media

import dev.kento.data.settings.Settings
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.PI
import kotlin.math.sin

/** Real localhost TCP/WebSocket and synthetic PCM16. No emulator, host audio device or service credentials. */
class VoiceDuplexTest {
    @Test fun pcmFramesCrossLocalWebSocketInOrderAndCancelWhileWaitingForAudio() = runBlocking {
        MockWebServer().use { server ->
            val finishedFrames = CompletableDeferred<Unit>()
            val disconnected = CompletableDeferred<Unit>()
            val received = mutableListOf<ByteArray>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val message = Json.parseToJsonElement(text).jsonObject
                    when (message.getValue("type").jsonPrimitive.content) {
                        "session.update" -> webSocket.send("""{"type":"session.updated"}""")
                        "input_audio_buffer.append" -> {
                            val bytes = Base64.getDecoder().decode(message.getValue("audio").jsonPrimitive.content)
                            received += bytes
                            // Send a transformed audio frame back through a real independent WebSocket direction.
                            val encoded = Base64.getEncoder().encodeToString(bytes.reversedArray())
                            webSocket.send("""{"type":"response.output_audio.delta","delta":"$encoded","item_id":"turn"}""")
                        }
                    }
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { disconnected.complete(Unit) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                    // The production client intentionally cancels rather than flushing queued microphone packets.
                    disconnected.complete(Unit)
                }
            }))
            val profile = Settings(provider = "openai", baseUrl = server.url("/v1").toString(), model = "fixture")
            val tones = List(25) { frame ->
                // One half-second of 440 Hz in the same 20 ms frames used by the microphone path.
                ByteBuffer.allocate(960).order(ByteOrder.LITTLE_ENDIAN).apply {
                    repeat(480) { sample ->
                        val position = frame * 480 + sample
                        putShort((12_000 * sin(2 * PI * 440 * position / 24_000)).toInt().toShort())
                    }
                }.array()
            }
            withTimeout(15_000) {
                val client = launch {
                    RealtimeSpeech().run(profile, "marin", "local") { link ->
                        assertEquals(24_000, link.sampleRate)
                        tones.forEach(link::send)
                        for (expected in tones) {
                            val event = link.receive() as VoiceEvent.Samples
                            assertArrayEquals(expected.reversedArray(), event.pcm)
                        }
                        finishedFrames.complete(Unit)
                        link.receive() // The remote end is now silent. Stop must still wake this wait.
                        fail("Socket was expected to be cancelled")
                    }
                }
                finishedFrames.await()
                client.cancelAndJoin()
                assertTrue(client.isCancelled)
                disconnected.await()
            }
            assertEquals(1, server.requestCount)
            assertEquals(tones.size, received.size)
            tones.indices.forEach { assertArrayEquals(tones[it], received[it]) }
        }
    }
}

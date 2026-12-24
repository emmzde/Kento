package dev.kento.data.media

import dev.kento.data.net.ProviderIssue
import dev.kento.data.settings.Settings
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class VoiceTransportTest {
    private fun service(server: MockWebServer, provider: String = "openai") =
        Settings(apiKey = "fixture-only", model = "voice-model", provider = provider,
            baseUrl = server.url(if (provider == "gemini") "/custom/v1beta" else "/v1").toString())

    @Test fun ttsIsOnePcmPostAndDoesNotReplayRedirectsOr503() = runBlocking {
        MockWebServer().use { server ->
            val endpoint = service(server)
            val expected = byteArrayOf(1, 2, 3, 4, 5, 6)
            server.enqueue(MockResponse().setHeader("Content-Type", "audio/pcm")
                .setChunkedBody(Buffer().write(expected), 3))
            val result = ByteArrayOutputStream()
            val api = SpeechOutput()
            api.read(endpoint, "Тест", "alloy") { result.write(it) }
            assertArrayEquals(expected, result.toByteArray())
            val request = server.takeRequest()
            assertEquals("/v1/audio/speech", request.path)
            assertEquals("Bearer fixture-only", request.getHeader("Authorization"))
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("\"pcm\"", body["response_format"].toString())
            assertEquals("\"Тест\"", body["input"].toString())
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/other")))
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", 0))
            server.enqueue(MockResponse().setResponseCode(400))
            for (code in listOf(307, 503)) {
                val failure = runCatching { api.read(endpoint, "x", "") {} }.exceptionOrNull()
                assertEquals(code, (failure as ProviderIssue).status)
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun malformedAudioAndInsecurePublicServerAreRejected() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{}"))
            val failure = runCatching { SpeechOutput().read(service(server), "x", "") { fail("Not audio") } }
            assertTrue(failure.exceptionOrNull() is ProviderIssue)
        }
        for (address in listOf("http://example.com", "https://user@example.com", "https://example.com/?a=b",
            "https://example.com/v1\\private", "http://unverified.local")) {
            assertTrue(runCatching { voiceUrl(address) }.exceptionOrNull() is ProviderIssue)
        }
        MockWebServer().use { server ->
            val account = service(server).copy(needsReview = true)
            assertTrue(runCatching { RealtimeProtocol(account, "").request() }.exceptionOrNull() is ProviderIssue)
            assertTrue(runCatching { SpeechOutput().read(account, "hello", "") {} }.exceptionOrNull() is ProviderIssue)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun liveConnectsToSelectedGeminiOriginAndHandlesBinaryTurns() = runBlocking {
        MockWebServer().use { server ->
            val sent = LinkedBlockingQueue<String>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    sent.add(text)
                    if ("setup" in text) webSocket.send("""{"setupComplete":{}}""".encodeUtf8())
                    else {
                        webSocket.send("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"data":"AQI=","mimeType":"audio/pcm;rate=24000"}}]},"outputTranscription":{"text":"Hi"}}}""".encodeUtf8())
                        webSocket.send("""{"serverContent":{"interrupted":true,"turnComplete":true},"usageMetadata":{"promptTokenCount":4,"candidatesTokenCount":3}}""")
                    }
                }
            }))
            val endpoint = service(server, "gemini")
            withTimeout(8_000) {
                RealtimeSpeech().run(endpoint, "Kore", "test") { socket ->
                    assertEquals(16_000, socket.sampleRate)
                    socket.send(byteArrayOf(1, 2))
                    assertArrayEquals(byteArrayOf(1, 2), (socket.receive() as VoiceEvent.Samples).pcm)
                    assertEquals(VoiceEvent.Transcript("Hi"), socket.receive())
                    assertSame(VoiceEvent.Interrupted, socket.receive())
                    val bill = (socket.receive() as VoiceEvent.TurnEnd).usage!!
                    assertEquals(4L, bill.input)
                    assertEquals(3L, bill.output)
                }
            }
            val request = server.takeRequest()
            assertEquals("/custom/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent", request.path)
            assertEquals("fixture-only", request.getHeader("x-goog-api-key"))
            assertTrue(sent.take().contains("models/voice-model"))
            assertTrue(sent.take().contains("audio/pcm;rate=16000"))
        }
    }

    @Test fun realtimeWaitsForUpdatedSessionAndTruncatesAtPlayedAudio() = runBlocking {
        MockWebServer().use { server ->
            val sent = LinkedBlockingQueue<String>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    sent.add(text)
                    when {
                        "session.update" in text -> {
                            webSocket.send("""{"type":"session.created"}""")
                            webSocket.send("""{"type":"session.updated"}""")
                        }
                        "input_audio_buffer.append" in text -> {
                            webSocket.send("""{"type":"response.output_audio.delta","delta":"AQI=","item_id":"item1","content_index":1}""")
                            webSocket.send("""{"type":"input_audio_buffer.speech_started"}""")
                        }
                        "conversation.item.truncate" in text -> webSocket.send(
                            """{"type":"response.done","response":{"status":"cancelled","usage":{"input_tokens":9,"output_tokens":2}}}""")
                    }
                }
            }))
            withTimeout(8_000) {
                RealtimeSpeech().run(service(server), "marin", "chat") { link ->
                    assertEquals(24_000, link.sampleRate)
                    link.send(byteArrayOf(1, 2))
                    val audio = link.receive() as VoiceEvent.Samples
                    assertEquals("item1", audio.item)
                    assertEquals(1, audio.part)
                    assertSame(VoiceEvent.Interrupted, link.receive())
                    link.truncate(audio.item, audio.part, 380)
                    assertEquals(9L, (link.receive() as VoiceEvent.TurnEnd).usage!!.input)
                }
            }
            val request = server.takeRequest()
            assertEquals("/v1/realtime?model=voice-model", request.path)
            assertEquals("Bearer fixture-only", request.getHeader("Authorization"))
            assertTrue(sent.poll(1, TimeUnit.SECONDS)!!.contains("24000"))
            assertTrue(sent.poll(1, TimeUnit.SECONDS)!!.contains("AQI="))
            assertTrue(sent.poll(1, TimeUnit.SECONDS)!!.contains("\"audio_end_ms\":380"))
        }
    }
}

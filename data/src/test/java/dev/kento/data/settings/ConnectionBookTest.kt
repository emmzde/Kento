package dev.kento.data.settings

import dev.kento.llm.ConnectionProxy
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ConnectionBookTest {
    private val json = Json { encodeDefaults = true }
    private val a = Settings(id = "work", apiKey = "a1-key", model = "one",
        systemPrompt = "personal instructions", memoryModel = "cheap", promptFormat = "block")
    private val b = Settings(id = "home", provider = "openai", apiKey = "b2-key",
        baseUrl = "https://api.openai.com/v1", model = "two",
        proxy = ConnectionProxy(username = "proxy-name", password = "proxy-pass"))
    private val book = ProfileBook(profiles = listOf(a, b), activeId = "work")

    @Test fun aHugeAnswerLimitIsNotCutToOneToken() {
        assertEquals(Int.MAX_VALUE, Sampling().withMaxTokens(999_999_999_999).maxTokens)
        assertEquals(1, Sampling().withMaxTokens(0).maxTokens)
        assertEquals(4_096, Sampling().withMaxTokens(4_096).maxTokens)
        assertNull(Sampling(maxTokens = 5).withMaxTokens(null).maxTokens)
    }

    @Test fun migratesBookFrom060WithoutRedirectingKeysOrLosingUserPreferences() {
        val raw = """{"version":2,"profiles":[{"id":"rl","apiKey":"keyA","model":"chat","memoryModel":"bg",
            "systemPrompt":"keep me","promptValues":"care","baseUrl":"https://invalid.example/v1",
            "sampling":{"chat":{"topP":0.8}}}],"activeId":"rl",
            "images":{"apiKey":"keyB","generationModel":"image1","editModel":"image2"},
            "speech":{"baseUrl":"https://api.groq.com/openai/v1","apiKey":"keyC","model":"whisper"}}"""
        val result = decodeBook(raw)
        assertEquals(3, result.version)
        assertEquals(3, result.profiles.size)
        assertEquals(REFUSELESS_URL, result.active.baseUrl)
        assertEquals("keyA", result.forRole("chat")!!.apiKey)
        assertEquals("bg", result.backgroundSettings().model)
        assertEquals("keyB", result.forRole("image")!!.apiKey)
        assertEquals("image2", result.forRole("edit")!!.model)
        assertEquals("groq", result.forRole("speech")!!.provider)
        assertEquals("keyC", result.forRole("speech")!!.apiKey)
        assertEquals("keep me", result.active.systemPrompt)
        assertEquals("care", result.active.promptValues)
        assertEquals(0.8, result.active.sampling().topP!!, 0.0)
        assertEquals(result, decodeBook(json.encodeToString(result)))
    }

    @Test fun activeAccountEditsNeverReplaceNeighboursOrReuseKeysOnOtherOrigins() {
        val edited = book.replace(a.copy(model = "other"))
        assertEquals(listOf(a.copy(model = "other"), b), edited.profiles)
        val changed = edited.put(b.copy(baseUrl = "https://other.example/v1"))
        assertEquals("", changed.profiles.last().apiKey)
        assertEquals(a.apiKey, changed.active.apiKey)
        assertEquals(4, book.secrets().size)
        assertTrue(book.secrets().all { it !in book.redact(book.secrets().joinToString()) })
    }

    @Test fun removalAndRoleResetsDoNotRerouteMessages() {
        val assigned = book.withRole("background", "home", "light").withRole("tts", "home", "voice")
            .withRole("speech", "home", "stt").withRole("voice", "home", "live")
        assertEquals("b2-key", assigned.forChat().backgroundSettings().apiKey)
        assertEquals("light", assigned.backgroundSettings().model)
        assertEquals("a1-key", assigned.forChat().apiKey)
        assertEquals("b2-key", assigned.speech.apiKey)
        assertNull(assigned.withRole("tts", "", "").forRole("tts"))
        val left = assigned.removeAccount("home")
        assertTrue(left.speech.apiKey.isBlank())
        assertTrue(left.roles.none { it.value.connectionId == "home" })
        assertTrue(left.forChat("home", "two").apiKey.isBlank())
        assertFalse(left.forChat("home", "two").configured)
    }

    @Test fun assistantSelectionDoesNotOverwriteTheStoredConnection() {
        val custom = AssistantProfile("guide", "Guide", instructions = "Guide only", connectionId = "home",
            modelId = "assistant", sampling = Sampling(temperature = 0.4), skillIds = setOf("notes"))
        val configured = book.copy(assistants = listOf(custom), activeAssistantId = "guide")
        val model = configured.forChat()
        assertEquals("assistant", model.model)
        assertEquals("Guide only", model.systemPrompt)
        assertEquals("block", model.promptFormat)
        assertEquals("b2-key", model.apiKey)
        assertEquals(setOf("notes"), model.skillIds)
        assertEquals(0.4, model.sampling().temperature!!, 0.0)
        assertEquals("one", configured.active.model)
        assertEquals("personal instructions", configured.active.systemPrompt)
        assertEquals("one", configured.forChat("work", "one").model)
        assertFalse(json.encodeToString(model).contains(a.apiKey))
    }

    @Test fun budgetsRespectBothTheWindowAndPerModelOutputLimit() {
        fun budget(window: Int) = a.copy(catalog = listOf(ModelOption("one", contextLength = window, maxOutput = 2048)))
            .historyBudget(1024)
        assertEquals(5120, budget(8192))
        assertEquals(HISTORY_TOKENS, budget(131072))
        assertEquals(HISTORY_TOKENS, budget(1_000_000))
        assertEquals(0, budget(101))
    }

    @Test fun variableInsertionIsLiteralAndDoesNotReevaluateNewPlaceholders() {
        val prompt = PromptTemplate("p", "Test", "{{ x }}: {{x}} + {{y}}")
        assertEquals(listOf("x", "y"), prompt.variables())
        assertEquals("{{y}}: {{y}} + okay", prompt.render(mapOf("x" to "{{y}}", "y" to "okay")))
    }
}

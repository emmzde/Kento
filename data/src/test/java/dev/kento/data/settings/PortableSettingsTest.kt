package dev.kento.data.settings

import dev.kento.data.log.Journal
import dev.kento.llm.Compatibility
import dev.kento.llm.ConnectionProxy
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PortableSettingsTest {
    private val account = Settings(apiKey = "fixture-credential-a", name = "one",
        compatibility = Compatibility(headers = mapOf("X-Team" to "private-account-value")),
        proxy = ConnectionProxy(host = "localhost", username = "proxy-user", password = "proxy-password"))
    private val prompts = listOf(PromptTemplate("old", "Review", "Summarize {{ document }}: {{scope}}."))
    private val book = ProfileBook(profiles = listOf(account), prompts = prompts)

    @Test fun promptsUseLocalIdsAndNeverReplaceAnotherTemplate() {
        val encoded = PromptLibrary.export(book)
        assertFalse(encoded.contains("old"))
        assertFalse(encoded.contains(account.apiKey))
        val imported = PromptLibrary.import(encoded)
        assertNotEquals(prompts.first().id, imported.first().id)
        assertEquals(listOf("document", "scope"), imported.first().variables())
        assertEquals(prompts, PromptLibrary.merge(prompts, imported))
        assertEquals(2, PromptLibrary.merge(prompts, imported.map { it.copy(text = "different") }).size)
        assertEquals("Summarize a: cost.", imported.first().render(mapOf("document" to "a", "scope" to "cost")))
        assertTrue(runCatching { PromptLibrary.import("""{"version":2,"prompts":[]}""") }.isFailure)
        assertTrue(runCatching { PromptLibrary.import("""[{"name":"x","text":false}]""") }.isFailure)
        assertTrue(runCatching { PromptLibrary.import("""[{"name":"x","text":" "}]""") }.isFailure)
    }

    @Test fun reportingAndPromptExportExcludeEveryAccountsSecrets() {
        val other = ConnectionPresets.get("openai").create("other").copy(apiKey = "second-connection-secret")
        val both = book.put(other)
        Journal.protect(both.secrets())
        try {
            assertEquals(5, both.secrets().size)
            for (value in both.secrets()) {
                assertFalse(Journal.mask("request error: " + value).contains(value))
                val unsafe = both.copy(prompts = listOf(PromptTemplate("id", "Example", "Look: " + value)))
                assertTrue(runCatching { PromptLibrary.export(unsafe) }.isFailure)
            }
        } finally { Journal.protect(emptyList()) }
    }

    @Test fun restoredLocalServerCannotSupplySpeechOrFallbackWithoutReview() {
        val restored = ConnectionPresets.get("ollama").create("local").copy(needsReview = true, model = "tiny")
        val current = book.put(restored).put(account.copy(model = "abc", reserve = mapOf("abc" to listOf(ModelRef("local", "tiny")))))
        assertFalse(restored.configured)
        for (role in listOf("voice", "tts", "image", "speech", "edit", "background", "chat")) {
            assertEquals(current, current.withRole(role, "local", "tiny"))
        }
        assertTrue(current.forChat().fallbacks.isEmpty())
        val accepted = current.put(restored.copy(needsReview = false))
        assertTrue(accepted.withRole("speech", "local", "tiny").speech.configured)
        assertEquals("local", accepted.forChat().fallbacks.single().id)
    }

    @Test fun changingTheChatProviderKeepsDefaultInstructionsAndClearsOnlyTheSelectedKey() {
        val initial = book.put(account.copy(systemPrompt = "I", promptValues = "II", promptFormat = "III", historyTokens = 4096))
        val next = initial.activate(ConnectionPresets.get("openrouter").create("next"))
        assertEquals(listOf("I", "II", "III"), with(next.forChat()) { listOf(systemPrompt, promptValues, promptFormat) })
        assertEquals(4096, next.forChat().historyTokens)
        assertTrue(next.active.apiKey.isEmpty())
        assertEquals(account.apiKey, next.removeAccount("next").active.apiKey)
        assertEquals("II", next.removeAccount("next").active.promptValues)
        val removed = initial.removeAccount(account.id)
        assertNotEquals(account.id, removed.activeId)
        assertFalse(removed.forChat(account.id, "old").configured)
        assertEquals("I", removed.active.systemPrompt)
    }

    @Test fun updatesAreOptInAndCannotPointOutsideTheRelease() {
        assertFalse(book.weeklyUpdates)
        val expected = ReleaseCheck.HOME + "/releases/download/v1.10.2/Kento.apk"
        fun json(url: String, tag: String = "v1.10.2") = buildJsonObject {
            put("tag_name", tag); put("body", "Notes")
            putJsonArray("assets") { addJsonObject { put("name", "Kento.apk"); put("browser_download_url", url) } }
        }.toString()
        val release = ReleaseCheck.decode(json(expected))
        assertEquals(expected, release.apk)
        assertTrue(release.newerThan("1.9.7"))
        assertFalse(release.newerThan("1.10.2"))
        assertFalse(release.newerThan("2.0.0"))
        assertNull(ReleaseCheck.decode(json("https://example.org/external.apk")).apk)
        assertNull(ReleaseCheck.decode(json(expected + "?other=true")).apk)
        for (tag in listOf("v1.1.0/../../apps", "nightly", "v1.0.0-beta", "1.0", "9999999999.1.1")) {
            assertTrue(runCatching { ReleaseCheck.decode(json(expected, tag)) }.isFailure)
        }
    }
}

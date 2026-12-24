package dev.kento.data.net

import dev.kento.data.settings.Settings
import dev.kento.llm.Compatibility
import dev.kento.llm.ConnectionProxy
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PortableProfileTest {
    @After fun clear() = RequestHistory.resetAll()

    @Test fun onlySelectedModelLearnsAndSecretsOrLogsCannotLeaveTheAccount() {
        val manual = Compatibility(
            headers = mapOf("X-Site" to "private-header"),
            outputField = "max_completion_tokens",
            models = mapOf("selected" to buildJsonObject { put("mergeRoles", true) },
                "other" to buildJsonObject { put("maxImages", 2) }),
            extra = Json.parseToJsonElement("""{"temperature":0.2,"nested":{
                "api_key":"not-portable","trace":"key-other-account","custom":"proxy-password","constant":"keep"}}""").jsonObject
        )
        val s = Settings(id = "private-account", model = "selected", provider = "custom", baseUrl = "https://private-origin.invalid",
            apiKey = "private-api-key", proxy = ConnectionProxy("http", "private-proxy.invalid", 3128,
                "private-username", "proxy-password"), compatibility = manual, logRequests = true,
            allSecrets = listOf("key-other-account"))
        RequestHistory.record(s, true, "", 10, 20, 42, "private-request-and-response", listOf(
            "stream_options:off", "role:developer", "output:max_tokens", "thoughts:reasoning_content"))
        RequestHistory.learn(s.copy(model = "other"), "protocol:anthropic")
        val raw = RequestHistory.portable(s).toJson()
        for (token in listOf("private-", "key-other-account", "proxy-password", "not-portable")) {
            assertFalse(token, token in raw)
        }
        val imported = Compatibility.fromJson(raw)
        assertTrue(imported.headers.isEmpty())
        assertEquals("keep", imported.extra.getValue("nested").jsonObject.str("constant"))
        val selected = imported.forModel("selected")
        assertTrue(selected.mergeRoles)
        assertEquals("developer", selected.systemRole)
        assertEquals(false, selected.streamOptions)
        assertEquals("max_completion_tokens", selected.outputField)
        assertEquals("response", selected.evidence.getValue("streamOptions").source)
        assertTrue(selected.evidence.getValue("streamOptions").expiresAt!! > System.currentTimeMillis())
        assertEquals("reasoning_content", selected.evidence.getValue("thoughts").note)
        assertEquals("auto", imported.forModel("other").protocol)
        assertEquals(2, imported.forModel("other").maxImages)
        assertNull(imported.forModel("other").streamOptions)
        assertNull(imported.forModel("future").streamOptions)
        assertEquals("private-header", s.compatibility.headers["X-Site"])
        assertTrue("private-request-and-response" in RequestHistory.read(s.id))
    }

    @Test fun disabledLearningAndResetNeverExportAStaleRule() {
        val s = Settings(id = "scoped", model = "m", provider = "custom")
        RequestHistory.learn(s, "tool_choice:legacy")
        assertEquals("legacy", RequestHistory.portable(s).forModel("m").toolChoice)
        val manual = s.copy(compatibility = Compatibility(autoTune = false, toolChoice = "name"))
        assertEquals("name", RequestHistory.portable(manual).forModel("m").toolChoice)
        RequestHistory.reset(s)
        assertEquals("auto", RequestHistory.portable(s).forModel("m").toolChoice)
    }
}

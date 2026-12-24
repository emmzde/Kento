package dev.kento.data.media

import dev.kento.data.db.Attachment
import dev.kento.data.db.Conversation
import dev.kento.data.db.Message
import dev.kento.data.db.Source
import dev.kento.data.db.UsageEntry
import dev.kento.data.db.encodeSources
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ChatArchiveTest {
    private val privateValue = "key-\"fiction\"-a"
    private val sample = ChatArchive(
        Conversation("chat", "Заголовок $privateValue", 100, leafId = 3),
        listOf(Message(1, "chat", "user", "Привет", createdAt = 10),
            Message(2, "chat", "assistant", "Первый ответ", parentId = 1, createdAt = 20),
            Message(3, "chat", "assistant", "Альтернатива $privateValue", parentId = 1, model = "sample",
                thoughts = "Проверить сумму", replay = "opaque-value", createdAt = 30,
                sources = encodeSources(listOf(Source("Ссылка $privateValue", "https://example.invalid"))),
                usage = """{"requests":1,"cost":0.02}""", toolLog = """[{"name":"read_file"}]""")),
        listOf(Attachment("f", "chat", 1, "notes.txt", "text/plain", 4, "hash")),
        listOf(UsageEntry("request", 30, "account", "sample", "chat", 3, "chat", """{"cost":0.02}""", "provider"))
    )

    @Test fun jsonRoundTripHasBothSiblingsLedgerAndSafeNestedValues() {
        val exported = Json.parseToJsonElement(sample.json(listOf(privateValue)).toString()).jsonObject
        val rows = exported.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(3, rows.size)
        assertEquals(3L, exported.getValue("leafId").jsonPrimitive.long)
        assertEquals(listOf(1L, 1L), rows.drop(1).map { it.getValue("parentId").jsonPrimitive.long })
        val last = rows.last()
        assertEquals("Проверить сумму", last.getValue("thoughts").jsonPrimitive.content)
        assertFalse(last.getValue("text").jsonPrimitive.content.contains(privateValue))
        assertFalse(last.getValue("sources").jsonArray.single().jsonObject.getValue("title").jsonPrimitive.content.contains(privateValue))
        assertFalse("opaque-value" in exported.toString())
        assertEquals("notes.txt", exported.getValue("attachments").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
        val billed = exported.getValue("usageLedger").jsonArray.single().jsonObject
        assertEquals(3, billed.getValue("messageId").jsonPrimitive.int)
        assertEquals("provider", billed.getValue("priceSource").jsonPrimitive.content)
        assertEquals(0.02, billed.getValue("usage").jsonObject.getValue("cost").jsonPrimitive.double, 0.0)
    }

    @Test fun markdownCanIndependentlyHideReasoningAndSources() {
        for (thoughts in listOf(true, false)) for (sources in listOf(true, false)) {
            val text = sample.markdown(listOf(privateValue), thoughts, sources)
            assertEquals(thoughts, "Проверить сумму" in text)
            assertEquals(sources, "https://example.invalid" in text)
            assertTrue("1970-01-01" in text && "notes.txt" in text && "sample" in text)
            assertFalse(privateValue in text)
        }
    }

    @Test fun previewDropsActiveMarkupAndLocalResourcesAndRequiresConsentPerDocument() {
        val html = """<head><meta http-equiv="refresh"><base href="https://example.invalid"></head>
            <script>function run(){}</script><a href="https://example.invalid">Read</a>
            <p onclick="run()">safe</p><iframe src="https://example.invalid"></iframe>
            <img src="file:///test"><img src="content://test"><img src="https://example.invalid/photo.png">
            <form action="https://example.invalid"><b>Visible</b></form>"""
        val first = previewDocument(html, false)
        val enabled = previewDocument(html, true)
        for (page in listOf(first, enabled)) {
            listOf("onclick", "<script", "<iframe", "<base", "file://", "content://", "refresh", "<form").forEach {
                assertFalse("$it must be stripped", it in page)
            }
            assertTrue("Read" in page && "Visible" in page && "safe" in page)
            assertTrue("default-src 'none'" in page && "script-src 'none'" in page)
        }
        assertFalse("photo.png" in first)
        assertTrue("photo.png" in enabled)
        assertEquals(first, previewDocument(html, false))
    }
}

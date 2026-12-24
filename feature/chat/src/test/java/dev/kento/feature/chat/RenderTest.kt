package dev.kento.feature.chat

import dev.kento.data.db.Message
import dev.kento.data.net.ImageModel
import dev.kento.data.settings.ImageEndpoint
import org.junit.Assert.*
import org.junit.Test

class RenderTest {
    @Test fun chatCachesAreIsolatedAndLateWorkersCannotRestoreClosedContent() {
        val outgoing = ChatRenderCache()
        val incoming = ChatRenderCache()
        val key = "temporary text" to 44f
        val paragraph = Rendered(org.commonmark.node.Document(), emptyList(), emptyList())
        val diagram = DiagramResult(error = "synthetic chart")
        outgoing.parsed.put(key, paragraph)
        outgoing.diagrams.put(key.first, diagram)
        assertSame(paragraph, outgoing.parsed.get(key))
        assertSame(diagram, outgoing.diagrams.get(key.first))
        assertNull(incoming.parsed.get(key))
        assertNull(incoming.diagrams.get(key.first))
        incoming.diagrams.put("other", diagram)
        outgoing.close()
        outgoing.parsed.put(key, paragraph)
        outgoing.diagrams.put(key.first, diagram)
        assertNull(outgoing.parsed.get(key))
        assertNull(outgoing.diagrams.get(key.first))
        assertSame(diagram, incoming.diagrams.get("other"))
    }

    @Test fun accessOrderAndMemoryLimitsAlsoHoldOnReplace() {
        val cache = RenderCache<String, String>(5) { _, text -> text.length }
        cache.put("a", "aa")
        cache.put("b", "bbb")
        assertEquals("aa", cache.get("a"))
        cache.put("c", "cc")
        assertNull(cache.get("b"))
        cache.put("a", "aaa")
        assertEquals("cc", cache.get("c"))
        cache.put("c", "123456")
        assertNull(cache.get("c"))
        assertEquals("aaa", cache.get("a"))
        cache.put("d", "12345")
        assertNull(cache.get("a"))
        assertEquals("12345", cache.get("d"))
    }

    @Test fun longCodeIsPagedLosslesslyIncludingUnicodeAtTheBoundary() {
        val text = "a\n".repeat(240) + "x".repeat(9_999) + "😃" + "z".repeat(32_000)
        val starts = codePageStarts(text)
        val chunks = starts.mapIndexed { i, start -> text.substring(start, starts.getOrNull(i + 1) ?: text.length) }
        assertTrue(chunks.all { it.isNotEmpty() && it.length <= 10_000 && !it.first().isLowSurrogate() })
        assertEquals(text, chunks.joinToString(""))
        assertEquals(240, starts[1])
    }
    @Test fun removedPaidSelectionIsNotSubstitutedAndRetryStaysOnItsConnection() {
        val normal = ImageModel("draw")
        val edit = ImageModel("edit", generate = false, edit = true, maxInputs = 1)
        val account = ImageEndpoint(apiKey = "fixture", connectionId = "original", catalog = listOf(normal, edit),
            generationModel = "removed", editModel = "edit")
        assertNull(account.option(0))
        assertEquals(edit, account.option(1))
        assertNull(account.option(2))
        assertEquals(normal, account.copy(generationModel = "").option(0))
        assertEquals(edit, account.retryModel("original", "edit", 1))
        assertNull(account.retryModel("another", "edit", 1))
        assertNull(account.retryModel("original", "edit", 0))
        assertNull(account.retryModel("original", "removed", 0))
        val other = account.copy(connectionId = "another", catalog = listOf(ImageModel("unexpected")))
        assertEquals(account, account.refreshed(other))
        assertEquals(account, account.refreshed(account.copy(catalog = emptyList())))
    }
    @Test fun eachLanguageHasDistinctKeywordOrMarkupRecognition() {
        val starts = mapOf("kt" to "suspend", "java" to "implements", "js" to "function", "ts" to "keyof",
            "py" to "elif", "c" to "typedef", "cpp" to "namespace", "cs" to "foreach", "swift" to "guard",
            "dart" to "mixin", "go" to "defer", "rust" to "trait", "scala" to "given", "php" to "echo",
            "rb" to "rescue", "sh" to "export", "ps1" to "Get-ChildItem", "sql" to "SELECT",
            "lua" to "until", "json" to "null", "yaml" to "yes", "html" to "<body>", "css" to "important")
        for ((language, code) in starts) {
            val tokens = mutableListOf<Ink>()
            syntaxTokens(code, language) { _, _, ink -> tokens += ink }
            assertEquals(language, listOf(Ink.KEYWORD), tokens)
            assertEquals(code, highlight(code, language).text)
        }
    }

    @Test fun multilineCommentsQuotesAndVeryLongStringsDoNotOverlapOrRecurse() {
        val code = "/* first\nsecond */ val a = \"a\\\"//b\" // comment\n" + "\"" + "\\n".repeat(90_000)
        val found = mutableListOf<Ink>()
        var last = 0
        syntaxTokens(code, "kotlin") { start, end, ink ->
            assertTrue(start >= last && start < end && end <= code.length)
            last = end
            found += ink
        }
        assertEquals(listOf(Ink.COMMENT, Ink.KEYWORD, Ink.STRING, Ink.COMMENT, Ink.STRING), found)
        assertEquals(code.length, last)
    }

    @Test fun searchReturnsTheOriginalReverseListIndexPastTheFirstPage() {
        val rows = (1L..95L).map { id -> Message(id, "chat", "assistant",
            if (id == 2L) "до\n" + "x".repeat(250) + " ИскомЫЙ текст\nпосле" else "строка $id") }.reversed()
        val hit = matchesInPath(rows, "  искомый ").single()
        assertEquals(2L, hit.id)
        assertEquals(93, hit.index)
        assertTrue("ИскомЫЙ" in hit.excerpt && '\n' !in hit.excerpt && hit.excerpt.length < 150)
        assertTrue(matchesInPath(rows, "  ").isEmpty())
    }

    @Test fun printUsesGfmAndEscapedHighlightedCodeButNeverLoadsRemoteImages() {
        val source = "| A | B |\n|---|---|\n| one | two |\n\n```kotlin\nval x = \"<script>\"\n```\n\n" +
            "<h1>literal</h1>\n\n![Photo](https://example.invalid/remote.png)"
        val html = printSection(source)
        assertTrue(html.contains("<table>") && html.contains("<td>one</td>"))
        assertTrue(html.contains("<span style=\"color:") && html.contains(">val</span>"))
        assertTrue("&lt;script&gt;" in html && "<script>" !in html)
        assertTrue("remote.png" !in html && "Photo" in html && "<h1>literal" !in html)
    }
}

package dev.kento.feature.chat

import dev.kento.data.db.Message
import org.junit.Assert.*
import org.junit.Test

class ChatSearchTest {
    @Test fun queryWordsAreSafeForAnFtsMatch() {
        assertEquals(listOf("маяк", "2026", "opens"), chatTerms("  Маяк: \"2026\" -opens* маяк "))
        assertEquals(emptyList<String>(), chatTerms(""))
        assertEquals(emptyList<String>(), chatTerms("\"*(){}[]^:-— % _ a я"))
        val long = chatTerms((1..50).joinToString(" ") { "слово$it" + "x".repeat(200) })
        assertEquals(6, long.size)
        assertTrue(long.all { it.length == 40 })
        // Whatever is typed, nothing but letters and digits reaches the query: no operators, quotes or columns.
        for (query in listOf("text:пароль NEAR/2 \"", "a' OR 1=1 --", "\u0000\u202E рейс", "👩‍🚀🎹", "İĞÜŞ ığüş"))
            assertTrue(query, chatTerms(query).all { term -> term.all(Char::isLetterOrDigit) })
    }

    @Test fun excerptSurroundsTheMatchWithoutMarkdown() {
        val text = "# Расписание\n\n" + "Вступление перед сутью. ".repeat(6) + "**Маяк** открыт с `09:40`. " + "И ещё немного текста. ".repeat(8)
        val line = chatExcerpt(text, listOf("маяк"))
        assertTrue(line, line.startsWith("…") && line.endsWith("…") && "Маяк открыт с 09:40" in line)
        assertTrue(line.none { it in "#*`\n" })
        assertEquals("Короткий ответ", chatExcerpt("Короткий ответ", listOf("нет")))
        assertEquals("", chatExcerpt("", listOf("маяк")))
    }

    /** "İ" takes two characters in lower case, so an index found in a lower-case copy pointed past the end of the text. */
    @Test fun lettersThatGrowInLowerCaseDoNotBreakTheExcerpt() {
        val text = "İ".repeat(200) + "maşın"
        assertTrue(chatExcerpt(text, listOf("maşın")).endsWith("maşın"))
        assertTrue(chatExcerpt("İSTANBUL", listOf("stanbul")).contains("İSTANBUL"))
    }

    @Test fun chatSearchFindsEveryMatchAndSurvivesOddQueries() {
        val rows = listOf("Маяк открыт", "Ответ без совпадений", "x".repeat(5_000) + " маяк " + "y".repeat(5_000), "").mapIndexed { i, text ->
            Message(id = i + 1L, chatId = "c", role = if (i % 2 == 0) "user" else "assistant", text = text)
        }
        val hits = matchesInPath(rows, " МАЯК ")
        assertEquals(listOf(1L, 3L), hits.map { it.id })
        assertEquals(listOf(0, 2), hits.map { it.index })
        assertTrue(hits[1].excerpt.let { it.startsWith("…") && it.endsWith("…") && it.length < 140 })
        for (query in listOf("", "   ", "нет такого", ".*[(", "\\", "x".repeat(20_000), "👩‍🚀")) assertEquals(query.take(10), 0, matchesInPath(rows, query).size)
    }
}

package dev.kento.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class StreamingTailTest {
    @Test fun shrinkingAnAnswerDropsItsEarlierParagraphAndCanStartAgainFromEmpty() {
        val blocks = LiveBlocks()
        blocks.advance("Старое\n\nхвост")
        assertEquals(listOf("Старое"), blocks.finished)
        blocks.advance("Новое")
        assertEquals(emptyList<String>(), blocks.finished)
        assertEquals(0, blocks.tailStart)
        blocks.advance("Новое\n\nтеперь")
        assertEquals(listOf("Новое"), blocks.finished)
        blocks.advance("")
        assertEquals(emptyList<String>(), blocks.finished)
        assertEquals(0, blocks.tailStart)
    }

    @Test fun aCorrectionAtEqualOrGreaterLengthReplacesEvenCompletedLines() {
        val blocks = LiveBlocks()
        blocks.advance("Старое\n\nхвост")
        blocks.advance("Другое\n\nхвост")
        assertEquals(listOf("Другое"), blocks.finished)
        val newer = "Дополнено\n\nдальше\n\nостаток"
        blocks.advance(newer)
        assertEquals(listOf("Дополнено", "дальше"), blocks.finished)
        assertEquals("остаток", newer.substring(blocks.tailStart))
    }

    @Test fun replacingClosingOrRemovingAFenceCannotLeakCodeOrItsLanguage() {
        val blocks = LiveBlocks()
        blocks.advance("текст\n\n```js\nx")
        assertEquals("```", blocks.fence)
        assertEquals("js", blocks.language)
        val kotlin = "текст\n\n~~~kotlin\r\nval x = 1"
        blocks.advance(kotlin)
        assertEquals("~~~", blocks.fence)
        assertEquals("kotlin", blocks.language)
        assertEquals("val x = 1", kotlin.substring(blocks.tailStart))
        blocks.advance(kotlin + "\n~~~\nготово")
        assertNull(blocks.fence)
        assertEquals("", blocks.language)
        assertEquals(listOf("текст", "~~~kotlin\r\nval x = 1\n~~~"), blocks.finished)
        blocks.advance(kotlin)
        assertEquals("~~~", blocks.fence)
        blocks.advance("обычный текст уже не содержит кода\n\nответ")
        assertNull(blocks.fence)
        assertEquals("", blocks.language)
        assertEquals(listOf("обычный текст уже не содержит кода"), blocks.finished)
    }

    @Test fun revealingAStableReplyReusesBlocksButMovingTheResearchSplitRebuildsThem() {
        val blocks = LiveBlocks()
        val head = "план\n\n"
        val body = "ответ\n\n🙂 далее"
        val full = head + body
        blocks.advance(body.take(7), full, head.length)
        val first = blocks.finished.single()
        for (end in 9..body.length) blocks.advance(body.take(end), full, head.length)
        val updated = full + "!"
        blocks.advance(body + "!", updated, head.length)
        assertSame(first, blocks.finished.single())
        blocks.advance(updated, updated)
        assertEquals(listOf("план", "ответ"), blocks.finished)
        blocks.advance(updated.take(head.length), updated)
        assertEquals(listOf("план"), blocks.finished)
    }

    @Test fun inlineClosuresKeepPairsOverlapsLinksAndEmoji() {
        val emoji = "👩🏽‍💻"
        assertEquals("***$emoji***", closeInline("***$emoji"))
        assertEquals("____$emoji", closeInline("____$emoji"))
        assertEquals("___${emoji}__", closeInline("___$emoji"))
        assertEquals("[$emoji](https://example.org) текст", closeInline("[$emoji](https://example.org) [текст](https://example"))
        assertEquals("$emoji - ещё", closeInline("$emoji - [ещё"))
        assertEquals("****$emoji****", closeInline("****$emoji****"))
    }

    @Test fun halfWrittenMarksAreClosedForRendering() {
        assertEquals("- **As of late 2026**", closeInline("- **As of late 2026"))
        assertEquals("see Wikipedia", closeInline("see [Wikipedia](https://en.wikipedia.org/wi"))
        assertEquals("code `x`", closeInline("code `x"))
        assertEquals("**done** and *open*", closeInline("**done** and *open"))
        assertEquals("plain text", closeInline("plain text"))
    }
}

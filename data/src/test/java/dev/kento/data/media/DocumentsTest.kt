package dev.kento.data.media

import dev.kento.data.net.ProviderIssue
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocumentsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun fileTypesAreExplicitAndTextIsValidated() {
        val data = mapOf("txt" to "Hello\nworld", "md" to "# Title", "json" to "{\"a\":1}",
            "csv" to "имя,число\r\nё,5", "py" to "def f():\n    return 1", "kt" to "fun f() = 1")
        data.forEach { (suffix, content) ->
            val file = folder.newFile("file.$suffix")
            file.writeText(content)
            val mime = checkNotNull(Documents.type(suffix, "application/octet-stream"))
            assertEquals(content.replace("\r\n", "\n"), Documents.read(file, mime))
            file.writeBytes(byteArrayOf(0, 1, 2))
            assertThrows(ProviderIssue::class.java) { Documents.read(file, mime) }
        }
        assertNull(Documents.type("exe", "text/plain"))
        assertNull(Documents.type("zip", "application/octet-stream"))
        val tooLarge = folder.newFile("long.txt")
        tooLarge.writeBytes(ByteArray(2 * 1024 * 1024 + 1) { 65 })
        assertThrows(ProviderIssue::class.java) { Documents.read(tooLarge, "text/plain") }
    }

    @Test fun detectsUtf8Utf16AndCyrillicWindowsTextWithoutReplacementCharacters() {
        val text = "Книжка Ёж"
        assertEquals(text, Documents.decode(("\ufeff" + text).toByteArray()))
        assertEquals(text, Documents.decode(("\ufeff" + text).toByteArray(Charsets.UTF_16LE)))
        assertEquals(text, Documents.decode(("\ufeff" + text).toByteArray(Charsets.UTF_16BE)))
        assertEquals(text, Documents.decode(text.toByteArray(charset("windows-1251"))))
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            Documents.decode(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte(), 0xc0.toByte()))
        }
    }

    @Test fun linesAreOneBasedAndBounded() {
        val text = (1..300).joinToString("\n") { "line $it" }
        assertEquals("line 3\nline 4", Documents.lines(text, 3, 4))
        assertEquals(200, Documents.lines(text, 5, null).lines().size)
        assertEquals("line 300", Documents.lines(text, 300, null))
        for ((start, end) in listOf(0 to 9, 3 to 2, 1 to 201, 300 to 301, 301 to 301))
            assertThrows(IllegalArgumentException::class.java) { Documents.lines(text, start, end) }
    }

    private fun word(xml: String, name: String = "word/document.xml") = folder.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(xml.toByteArray())
            zip.closeEntry()
        }
    }

    @Test fun wordReadsRunsBreaksAndTabsOnlyFromDocumentBody() {
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
            <w:body><w:p><w:r><w:t>ABC&amp;</w:t><w:tab/><w:t>Д</w:t><w:br/><w:t>E</w:t></w:r></w:p>
            <w:p><w:r><w:t>2</w:t></w:r></w:p></w:body></w:document>"""
        assertEquals("ABC&\tД\nE\n2", Documents.read(word(xml), Documents.DOCX))
        for (broken in listOf(word(xml, "other.xml"), word(xml.dropLast(2)),
            word("<!DOCTYPE document>" + xml), folder.newFile().apply { writeText("invalid") }))
            assertThrows(ProviderIssue::class.java) { Documents.read(broken, Documents.DOCX) }
    }
}

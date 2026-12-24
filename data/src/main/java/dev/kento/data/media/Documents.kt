package dev.kento.data.media

import dev.kento.core.text.tr
import dev.kento.data.net.ProviderIssue
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/** Documents never leave private storage as paths; only the validated text is given to a tool. */
internal object Documents {
    const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    private const val MAX_XML = 8 * 1024 * 1024
    private const val MAX_TEXT = 2 * 1024 * 1024
    private val types = mapOf("docx" to DOCX, "txt" to "text/plain", "md" to "text/markdown",
        "markdown" to "text/markdown", "csv" to "text/csv", "tsv" to "text/tab-separated-values",
        "json" to "application/json", "jsonl" to "application/x-ndjson", "xml" to "application/xml")
    private val sources = ("kt kts java gradle c h cpp cxx cc hpp cs rs go swift m mm dart py pyw js jsx mjs cjs ts tsx " +
        "rb php scala lua sh bat cmd ps1 sql css scss less html htm vue svelte yaml yml toml ini conf properties " +
        "diff patch log tex r asm pl groovy proto gd gql graphql dockerfile gitignore").split(' ').toSet()

    fun type(extension: String, hint: String): String? = types[extension] ?: when {
        extension in sources -> "text/plain"
        extension.isNotEmpty() -> null
        hint == DOCX -> DOCX
        hint in types.values -> hint
        hint.startsWith("text/") -> "text/plain"
        else -> null
    }

    fun isDocument(mime: String) = mime in types.values

    fun read(file: File, mime: String): String {
        try {
            require(isDocument(mime))
            val text = if (mime == DOCX) word(file) else {
                if (file.length() > MAX_TEXT) throw ProviderIssue(tr("Текстовый файл больше 2 МБ"))
                decode(file.readBytes())
            }
            require(text.isNotBlank() && text.none { it.isISOControl() && it !in "\n\t\r\u000c" })
            return text.replace("\r\n", "\n").replace('\r', '\n')
        } catch (e: ProviderIssue) { throw e }
        catch (_: Exception) { throw ProviderIssue(if (mime == DOCX) tr("Не удалось прочитать DOCX. Проверьте файл и защиту паролем") else
            tr("Не удалось прочитать текст. Сохраните файл в UTF-8")) }
    }

    /** A BOM is authoritative; a malformed UTF-8 file with a BOM is not a legacy file. */
    internal fun decode(bytes: ByteArray): String {
        fun strict(cs: Charset, offset: Int = 0) = cs.newDecoder().decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        fun byte(i: Int) = bytes.getOrNull(i)?.toInt()?.and(255)
        return when {
            byte(0) == 0xef && byte(1) == 0xbb && byte(2) == 0xbf -> strict(Charsets.UTF_8, 3)
            byte(0) == 0xff && byte(1) == 0xfe -> strict(Charsets.UTF_16LE, 2)
            byte(0) == 0xfe && byte(1) == 0xff -> strict(Charsets.UTF_16BE, 2)
            else -> try { strict(Charsets.UTF_8) } catch (_: CharacterCodingException) {
                // Russian Windows exports. Do not label arbitrary binary bytes as readable code.
                strict(Charset.forName("windows-1251")).also { text ->
                    require(text.count { it in 'А'..'я' || it == 'ё' || it == 'Ё' } >= 2)
                }
            }
        }
    }

    /** Read one bounded entry, never extract archives, dereference relationships or visit embedded objects. */
    private fun word(file: File): String {
        val xml = ZipFile(file).use { zip ->
            require(zip.size() <= 4096)
            val entry = requireNotNull(zip.getEntry("word/document.xml"))
            require(entry.size in 1L..MAX_XML.toLong())
            val bytes = ByteArray(entry.size.toInt())
            zip.getInputStream(entry).use { input ->
                java.io.DataInputStream(input).readFully(bytes)
                require(input.read() == -1)
            }
            require(java.util.zip.CRC32().apply { update(bytes) }.value == entry.crc)
            decode(bytes)
        }
        // Check the decoded text itself, then give that same string (not the original bytes) to SAX.
        // Android's built-in parser doesn't support disallow-doctype-decl on every API level.
        require(!xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true))
        val out = StringBuilder()
        val wordNamespace = setOf("http://schemas.openxmlformats.org/wordprocessingml/2006/main",
            "http://purl.oclc.org/ooxml/wordprocessingml/main")
        val handler = object : DefaultHandler() {
            var text = false
            var depth = 0
            var body = false
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                throw SAXException("External entities not supported")
            override fun startElement(uri: String, local: String, qName: String, attributes: Attributes) {
                require(++depth <= 256)
                if (uri !in wordNamespace) return
                when (local) {
                    "body" -> body = true
                    "t" -> text = body
                    "tab" -> if (body) out.append('\t')
                    "br", "cr" -> if (body) out.append('\n')
                }
            }
            override fun characters(chars: CharArray, start: Int, length: Int) {
                if (text) {
                    require(out.length + length <= MAX_TEXT)
                    out.append(chars, start, length)
                }
            }
            override fun endElement(uri: String, local: String, qName: String) {
                depth--
                if (uri !in wordNamespace) return
                when (local) {
                    "t" -> text = false
                    "p" -> if (body) out.append('\n')
                    "body" -> body = false
                }
            }
        }
        SAXParserFactory.newInstance().apply { isNamespaceAware = true; isValidating = false }
            .newSAXParser().parse(InputSource(StringReader(xml)), handler)
        return out.toString().trimEnd('\n')
    }

    /** One-based inclusive. A missing end means up to 200 lines, not the entire document. */
    internal fun lines(text: String, start: Int, end: Int?): String {
        require(start > 0 && (end == null || end >= start && end - start < 200))
        val result = text.lineSequence().drop(start - 1).take(if (end == null) 200 else end - start + 1).toList()
        require(result.isNotEmpty() && (end == null || result.size == end - start + 1))
        val excerpt = result.joinToString("\n")
        if (excerpt.length <= 32_000) return excerpt
        return excerpt.take(31_950) + "\n[Excerpt truncated at 31950 characters.]"
    }
}

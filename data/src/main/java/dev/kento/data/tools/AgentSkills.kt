package dev.kento.data.tools

import dev.kento.core.text.tr
import dev.kento.data.web.webFetch
import dev.kento.data.web.webHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.ZipInputStream

/** An imported, previewed snapshot. No remote URLs are fetched when the assistant uses it. */
@Serializable
data class AgentSkill(
    val name: String,
    val description: String,
    val instructions: String,
    val files: Map<String, String> = emptyMap(),
    val skipped: List<String> = emptyList()
) {
    fun sizeBytes() = instructions.toByteArray().size + files.entries.sumOf { (path, data) ->
        path.toByteArray().size + data.toByteArray().size
    } + skipped.sumOf { it.toByteArray().size }
}

object SkillImport {
    const val MAX_MARKDOWN = 64 * 1024
    const val MAX_SKILL = 384 * 1024
    const val MAX_LIBRARY = 1024 * 1024
    private const val MAX_FILES = 64
    private const val MAX_ARCHIVE = 2 * 1024 * 1024
    private val validName = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    private val extensions = setOf("md", "txt", "csv", "json", "yaml", "yml", "xml", "toml", "tsv", "rst", "html", "css")

    /** Accept the scalar subset of YAML front matter. No tags, includes, aliases or executable objects. */
    fun parse(input: String): AgentSkill {
        require(input.toByteArray().size <= MAX_MARKDOWN)
        val lines = input.removePrefix("\uFEFF").replace("\r\n", "\n").split('\n')
        require(lines.first().trimEnd() == "---")
        val end = (1 until lines.size).firstOrNull { lines[it].trimEnd() == "---" } ?: error("Missing header")
        val fields = mutableMapOf<String, String>()
        var i = 1
        while (i < end) {
            val line = lines[i++]
            if (line.isBlank() || line[0].isWhitespace() || line.startsWith("#")) continue
            val key = line.substringBefore(':').trim()
            if (key != "name" && key != "description") continue
            require(key !in fields && ':' in line)
            val value = line.substringAfter(':').trim()
            fields[key] = when {
                value in setOf(">", ">-", ">+", "|", "|-", "|+") -> {
                    val start = i
                    while (i < end && (lines[i].isBlank() || lines[i][0].isWhitespace())) i++
                    lines.subList(start, i).joinToString(if (value.startsWith(">")) " " else "\n") { it.trim() }
                }
                value.startsWith('"') -> Json.decodeFromString<String>(value)
                value.startsWith('\'') -> {
                    require(value.length > 1 && value.endsWith('\''))
                    value.drop(1).dropLast(1).replace("''", "'")
                }
                else -> {
                    require(!value.startsWith('*') && !value.startsWith('&') && !value.startsWith('!'))
                    value.substringBefore(" #")
                }
            }.trim()
        }
        val name = fields.getValue("name")
        val description = fields.getValue("description")
        require(name.length in 1..64 && validName.matches(name) && description.length in 1..1024)
        require('\u0000' !in input && lines.drop(end + 1).any { it.isNotBlank() })
        return AgentSkill(name, description, input)
    }

    private fun checked(path: String): String {
        require(path.length in 1..240 && '\\' !in path && ':' !in path && path.none { it.isISOControl() })
        val parts = path.split('/')
        require(parts.size <= 12 && parts.none { it.isBlank() || it == "." || it == ".." })
        return path
    }

    private fun String.textFile() = substringBefore('/') in setOf("references", "assets") &&
        substringAfterLast('.', "").lowercase() in extensions

    /** Backups can be edited outside Kento. Apply the same file and header rules on restore. */
    internal fun validateSnapshot(skill: AgentSkill): AgentSkill {
        val parsed = parse(skill.instructions)
        require(parsed.name == skill.name && parsed.description == skill.description)
        require(skill.files.size + skill.skipped.size < MAX_FILES)
        for ((path, text) in skill.files) {
            require(checked(path).textFile() && '\u0000' !in text && text.toByteArray().size <= MAX_MARKDOWN)
        }
        skill.skipped.forEach(::checked)
        require(skill.sizeBytes() <= MAX_SKILL)
        return skill
    }

    private fun utf8(bytes: ByteArray) = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    private fun InputStream.limited(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val b = ByteArray(8192)
        while (true) {
            val count = read(b)
            if (count < 0) break
            require(out.size() + count <= limit)
            out.write(b, 0, count)
        }
        return out.toByteArray()
    }

    fun read(input: InputStream): AgentSkill {
        val bytes = input.limited(MAX_ARCHIVE)
        return if (bytes.size > 3 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) zip(bytes.inputStream())
            else parse(utf8(bytes))
    }

    /** Read only in memory. Limit inflated bytes as well as input, and never materialize executable files. */
    fun zip(input: InputStream): AgentSkill {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(input).use { stream ->
            var left = MAX_ARCHIVE
            var count = 0
            while (true) {
                val entry = stream.nextEntry ?: break
                require(++count <= MAX_FILES * 2)
                val path = checked(entry.name.removeSuffix("/"))
                val bytes = stream.limited(left)
                left -= bytes.size
                if (entry.isDirectory) continue
                require(path !in entries && entries.size < MAX_FILES)
                entries[path] = bytes
            }
        }
        return assemble(entries)
    }

    private fun assemble(entries: Map<String, ByteArray>): AgentSkill {
        val main = entries.keys.single { it.substringAfterLast('/') == "SKILL.md" }
        val root = main.removeSuffix("SKILL.md")
        val skill = parse(utf8(entries.getValue(main)))
        val files = linkedMapOf<String, String>()
        val skipped = mutableListOf<String>()
        var size = skill.sizeBytes()
        for ((path, bytes) in entries) {
            if (path == main || !path.startsWith(root)) continue
            val relative = checked(path.removePrefix(root))
            val text = if (relative.textFile() && bytes.size <= MAX_MARKDOWN)
                runCatching { utf8(bytes) }.getOrNull()?.takeUnless { '\u0000' in it } else null
            if (text == null) skipped += relative
            else {
                size += bytes.size
                require(size <= MAX_SKILL)
                files[relative] = text
            }
        }
        return validateSnapshot(skill.copy(files = files, skipped = skipped))
    }

    /** Import public GitHub folder URLs only. No arbitrary downloads, redirects, submodules or symlinks. */
    suspend fun github(link: String): AgentSkill = github(link, webHttp)

    internal suspend fun github(link: String, client: OkHttpClient): AgentSkill = withContext(Dispatchers.IO) {
        val url = link.trim().toHttpUrl()
        require(url.isHttps && url.host == "github.com" && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null)
        val segments = url.pathSegments.dropLastWhile { it.isEmpty() }
        require(segments.size == 2 || (segments.size >= 4 && segments[2] == "tree"))
        segments.forEach { require('/' !in it); checked(it) }
        val path = segments.drop(4)
        val root = "https://api.github.com/".toHttpUrl().newBuilder().addPathSegment("repos")
            .addPathSegment(segments[0]).addPathSegment(segments[1]).addPathSegment("contents")
        segments.getOrNull(3)?.let { root.addQueryParameter("ref", it) }
        val base = root.build()
        suspend fun get(parts: List<String>, raw: Boolean, limit: Long): ByteArray {
            val target = base.newBuilder().apply { (path + parts).forEach { addPathSegment(it) } }.build()
            val request = Request.Builder().url(target)
                .header("Accept", if (raw) "application/vnd.github.raw+json" else "application/vnd.github+json").build()
            val page = webFetch(client, request, limit)
            require(!page.redirect)
            return page.bytes
        }
        val entries = linkedMapOf<String, ByteArray>()
        var left = MAX_SKILL
        var nodes = 0
        suspend fun walk(parts: List<String>) {
            require(parts.size < 8)
            val listing = Json.parseToJsonElement(utf8(get(parts, false, 524_288))).jsonArray
            for (item in listing) {
                val child = item.jsonObject
                val name = checked(child.text("name") ?: error("Invalid directory"))
                require('/' !in name)
                if (parts.isEmpty() && name !in setOf("SKILL.md", "references", "scripts", "assets")) continue
                require(++nodes <= MAX_FILES)
                val next = parts + name
                val relative = checked(next.joinToString("/"))
                when (child.text("type")) {
                    "dir" -> if (name == "scripts") entries["$relative/*"] = byteArrayOf() else walk(next)
                    "file" -> {
                        if (relative != "SKILL.md" && !relative.textFile()) {
                            entries[relative] = byteArrayOf()
                            continue
                        }
                        val bytes = get(next, true, minOf(left, MAX_MARKDOWN).toLong())
                        left -= bytes.size
                        entries[relative] = bytes
                    }
                }
            }
        }
        walk(emptyList())
        assemble(entries)
    }
}

internal fun skillTools(available: List<AgentSkill>): List<ChatTool> {
    if (available.isEmpty()) return emptyList()
    val skills = available.associateBy { it.name }
    fun tool(file: Boolean) = object : ChatTool {
        override val name = if (file) "read_skill_file" else "use_skill"
        override val source = "imported skill"
        override val schema = functionSchema(name, if (file) "Read one listed text file from an enabled skill."
            else "Open an enabled skill by name. Returns SKILL.md and its text file names. Scripts never run.",
            required = if (file) listOf("name", "path") else listOf("name")) {
            putJsonObject("name") { put("type", "string") }
            if (file) putJsonObject("path") { put("type", "string") }
        }
        override fun status(args: JsonObject) = tr("Открываю навык")
        override suspend fun run(args: JsonObject): ToolOutput {
            val skill = skills[args.text("name")] ?: throw ToolRefusal("Skill not enabled")
            if (file) {
                val path = args.text("path") ?: throw ToolRefusal("Missing file name")
                return ToolOutput(skill.files[path]?.take(24_000) ?: throw ToolRefusal("Unknown or unavailable skill file"))
            }
            return ToolOutput(buildJsonObject {
                put("SKILL.md", skill.instructions)
                putJsonArray("files") { skill.files.keys.sorted().forEach { add(it) } }
            }.toString())
        }
    }
    return listOf(tool(false), tool(true))
}

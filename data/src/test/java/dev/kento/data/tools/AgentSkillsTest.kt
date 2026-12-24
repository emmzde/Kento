package dev.kento.data.tools

import dev.kento.data.memory.SystemPrompt
import dev.kento.data.net.Provider
import dev.kento.data.net.RefuselessSse
import dev.kento.data.net.Turn
import dev.kento.data.settings.Settings
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AgentSkillsTest {
    private val text = """
        ---
        name: sample-skill
        description: >-
          Compare two
          product names.
        metadata:
          name: not-the-top-level-name
        ---
        # Procedure
        INSTRUCTIONS_SENTINEL
    """.trimIndent()

    private fun archive(vararg files: Pair<String, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            files.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name)); zip.write(content.toByteArray()); zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test fun readsPlainFilesAndOnlySimpleYamlScalars() {
        val parsed = SkillImport.read(("\uFEFF" + text.replace("\n", "\r\n")).byteInputStream())
        assertEquals("sample-skill", parsed.name)
        assertEquals("Compare two product names.", parsed.description)
        assertEquals("quote: text", SkillImport.parse("---\nname: 'abc'\ndescription: \"quote: text\"\n---\nA").description)
        listOf("missing header", text.substringBeforeLast("---"), text.replace("sample-skill", "Bad--Name"),
            text.replace("sample-skill", "bad\nname: duplicate"), text.replace("sample-skill", "&invalid"),
            text.replace("description:", "missing:"), text + "x".repeat(SkillImport.MAX_MARKDOWN)).forEach {
            assertTrue(runCatching { SkillImport.parse(it) }.isFailure)
        }
    }

    @Test fun archiveCannotTraverseFoldersOrInflatePastTheCap() {
        listOf("../outside.md", "folder/../../outside.md", "folder/..\\other.txt", "C:/escape", "/absolute",
            "references/../other.md", "./other", "nested/SKILL.md").forEach { name ->
            val raw = archive("SKILL.md" to text, name to "x")
            assertTrue(name, runCatching { SkillImport.read(raw.inputStream()) }.isFailure)
        }
        val large = archive("SKILL.md" to text, "assets/large.txt" to "x".repeat(2 * 1024 * 1024))
        assertTrue(runCatching { SkillImport.read(large.inputStream()) }.isFailure)
    }

    @Test fun aRestoredSkillCannotSmuggleInScriptsOrAlterItsDeclaredName() {
        val expected = SkillImport.parse(text)
        listOf(expected.copy(name = "changed"),
            expected.copy(files = mapOf("scripts/guide.txt" to "must not run")),
            expected.copy(files = mapOf("assets/../sibling.txt" to "invalid")),
            expected.copy(files = mapOf("references/too-long.md" to "x".repeat(SkillImport.MAX_MARKDOWN + 1)))
        ).forEach { skill ->
            assertTrue(runCatching { ToolSettings(skills = listOf(skill)).forBackup() }.isFailure)
        }
    }

    @Test fun githubImportsOnlyTheSelectedFolderThroughTheContentsApi() = runBlocking {
        MockWebServer().use { mock ->
            mock.enqueue(MockResponse().setBody("""[{"name":"SKILL.md","type":"file"},{"name":"scripts","type":"dir"},
                {"name":"references","type":"dir"},{"name":"extra.txt","type":"file"}]"""))
            mock.enqueue(MockResponse().setBody(text))
            mock.enqueue(MockResponse().setBody("""[{"name":"guide.md","type":"file"},{"name":"binary.jpg","type":"file"}]"""))
            mock.enqueue(MockResponse().setBody("Guide"))
            val requests = java.util.concurrent.ConcurrentLinkedQueue<okhttp3.HttpUrl>()
            val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
                val request = chain.request()
                requests += request.url
                chain.proceed(request.newBuilder().url(mock.url("/fixture")).build())
            }.build()
            val folder = "https://github.com/owner/project/tree/main/docs/sample-skill"
            val loaded = SkillImport.github(folder, client)
            assertEquals(mapOf("references/guide.md" to "Guide"), loaded.files)
            assertTrue(loaded.skipped.contains("scripts/*"))
            assertEquals(listOf("", "/SKILL.md", "/references", "/references/guide.md").map {
                "https://api.github.com/repos/owner/project/contents/docs/sample-skill$it?ref=main"
            }, requests.map { it.toString() })
            assertTrue(runCatching { SkillImport.github("https://other.invalid/owner/project", client) }.isFailure)
            assertEquals(4, mock.requestCount)
            mock.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/new"))
            assertTrue(runCatching { SkillImport.github(folder, client) }.isFailure)
            assertEquals(5, mock.requestCount)
        }
    }

    @Test fun referenceFilesLoadOnlyAfterExplicitCallAndNoScriptsAreExposed() = runBlocking {
        val raw = archive("sample-skill/SKILL.md" to text, "sample-skill/scripts/build.sh" to "NEVER_LOAD",
            "sample-skill/assets/thumb.jpg" to "binary", "sample-skill/references/guide.md" to "REFERENCE_SENTINEL",
            "sample-skill/assets/template.json" to "{}")
        val skill = SkillImport.read(raw.inputStream())
        assertEquals(setOf("references/guide.md", "assets/template.json"), skill.files.keys)
        assertEquals(listOf("scripts/build.sh", "assets/thumb.jpg"), skill.skipped)
        val config = ToolSettings(skills = listOf(skill, skill.copy(name = "disabled-skill")))
        val s = Settings(model = "m", skillIds = setOf(skill.name), tools = config)
        val tools = skillTools(config.enabledSkills(s.skillIds))
        val names = tools.map { it.name }.toSet()
        assertEquals(setOf("use_skill", "read_skill_file"), names)
        val prompt = SystemPrompt.build(s, names)
        assertTrue(prompt.contains("sample-skill: Compare two product names."))
        assertFalse(prompt.contains("disabled-skill"))
        assertFalse(prompt.contains("INSTRUCTIONS_SENTINEL"))
        assertFalse(prompt.contains("REFERENCE_SENTINEL"))
        assertFalse(SystemPrompt.build(s.copy(skillIds = emptySet()), names).contains("sample-skill"))
        val helper = tools.single { it.name == "read_skill_file" }
        for (path in listOf("scripts/build.sh", "../SKILL.md", "assets/thumb.jpg")) {
            val blocked = runCatching { helper.run(buildJsonObject { put("name", skill.name); put("path", path) }) }
            assertTrue(blocked.exceptionOrNull() is ToolRefusal)
        }
        MockWebServer().use { server ->
            server.enqueue(RefuselessSse.call("use_skill", """{"name":"sample-skill"}"""))
            server.enqueue(RefuselessSse.call("read_skill_file", """{"name":"sample-skill","path":"references/guide.md"}"""))
            server.enqueue(RefuselessSse.answer("ok"))
            val result = ToolLoop(Provider(base = { server.url("/v1").toString() })).stream(s,
                listOf(Turn("system", prompt), Turn("user", "compare")), tools).toList().joinToString("") { it.text }
            assertEquals("ok", result)
            val turns = (1..3).map {
                Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.getValue("messages").jsonArray
            }
            assertTrue(turns.all { it.first().jsonObject.text("content") == prompt })
            assertFalse(turns.first().toString().contains("INSTRUCTIONS_SENTINEL"))
            assertTrue(turns[1].toString().contains("INSTRUCTIONS_SENTINEL"))
            assertFalse(turns[1].toString().contains("REFERENCE_SENTINEL"))
            assertTrue(turns.last().toString().contains("REFERENCE_SENTINEL"))
            assertFalse(turns.any { it.toString().contains("NEVER_LOAD") })
            assertEquals(prompt, SystemPrompt.build(s, names))
        }
    }
}

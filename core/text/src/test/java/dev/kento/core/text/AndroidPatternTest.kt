package dev.kento.core.text

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Android compiles patterns with ICU, which rejects a brace outside a quantifier or a character class; the desktop JVM
 * takes it as a literal. Such a pattern passes every JVM test and then crashes the app, as the page parser of the web
 * search did, so the sources are checked here, where CI has no device.
 */
class AndroidPatternTest {
    @Test fun everyPatternOfTheAppIsValidOnAndroid() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        val literal = Regex("Regex\\(\\s*(?:\"\"\"([\\s\\S]*?)\"\"\"|\"((?:[^\"\\\\\\n]|\\\\.)*)\")")
        var patterns = 0
        val broken = mutableListOf<String>()
        root.walkTopDown().onEnter { !it.name.startsWith(".") && it.name != "build" && it != File(root, "qa") }
            .filter { it.extension == "kt" && "${File.separator}src${File.separator}main${File.separator}" in it.path }
            .forEach { file ->
                literal.findAll(file.readText()).forEach { match ->
                    patterns++
                    val pattern = match.groups[1]?.value ?: match.groupValues[2].replace("\\\\", "\\")
                    if (looseBrace(pattern)) broken += "${file.name}: $pattern"
                }
            }
        assertTrue("Only $patterns patterns found", patterns > 50)
        assertTrue("Escape the braces of:\n" + broken.joinToString("\n"), broken.isEmpty())
    }

    @Test fun looseBracesAreRecognized() {
        assertTrue(looseBrace("""(?<=})\s*a"""))
        assertTrue(looseBrace("""a{b}"""))
        assertTrue(looseBrace("""\{x}"""))
        for (fine in listOf("""\{x\}""", """a{2}b{3,}c{1,90}""", """[^{}]{1,5}""", """\p{L}\P{Nd}[\p{Zs}{}]""", """[]{}]x""", """[^]}]"""))
            assertFalse(fine, looseBrace(fine))
    }

    /** True when a brace is neither escaped, inside a character class, a quantifier nor a \p{…} property. */
    private fun looseBrace(pattern: String): Boolean {
        val rest = pattern.replace(Regex("""\\[pPxN]\{[^}]*\}"""), "").replace(Regex("""\\[\s\S]"""), "")
            .replace(Regex("""\[\^?\]?[^\]]*\]"""), "").replace(Regex("""\{\d+(?:,\d*)?\}"""), "")
        return '{' in rest || '}' in rest
    }
}

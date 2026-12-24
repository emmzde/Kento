package dev.kento.feature.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString

/** The same token stream feeds Compose and printed HTML. No backtracking regex or per-line WebView. */
internal enum class Ink(val screen: Color, val paper: String) {
    COMMENT(Color(0xFF9DA5B2), "#586676"),
    STRING(Color(0xFFCAD9B3), "#33622e"),
    KEYWORD(Color(0xFFCEB6EA), "#603893"),
    NUMBER(Color(0xFFE6BD90), "#954817"),
    NAME(Color(0xFF99CBE9), "#0e5685");

    val style = SpanStyle(color = screen)
}

private class Grammar(
    words: String,
    val line: String,
    val block: Pair<String, String>?,
    val quoted: String,
    val name: String
) {
    val keywords = words.split(' ').toSet()
}

private val grammars: Map<String, Grammar> = buildMap {
    val common = "if else while for do return break continue switch case default true false null "
    val objects = common + "class private public protected static this super abstract final interface new import try catch throw finally void extends implements enum "
    val c = common + "int char long float double short signed unsigned void static struct union const volatile typedef sizeof extern enum inline "
    val web = objects + "export function let const var async await of in typeof instanceof yield undefined delete from get set debugger "
    val cBlock = "/*" to "*/"
    fun language(names: String, words: String, line: String = "//", block: Pair<String, String>? = cBlock, quotes: String = "\"'") {
        val grammar = Grammar(words, line, block, quotes, names.substringBefore(' '))
        for (name in names.split(' ')) put(name, grammar)
    }
    language("kotlin kt kts", objects + "fun object data val var package companion is as when in suspend internal inline sealed open override operator by it lateinit typealias out reified")
    language("java", objects + "package record var byte short int long float double char boolean throws transient native synchronized instanceof permits sealed yield")
    language("javascript js jsx mjs cjs", web, quotes = "\"'`")
    language("typescript ts tsx mts", web + "as type declare readonly unknown keyof any namespace string number never boolean infer satisfies", quotes = "\"'`")
    language("python py py3", "def elif class if else from return for in while is not and or import as yield break continue try except finally lambda async await with del pass raise global nonlocal assert True False None match case", "#", null)
    language("c h", c + "restrict _Bool _Atomic _Complex")
    language("cpp c++ cxx hpp", c + objects + "namespace using auto template typename constexpr nullptr noexcept virtual friend bool operator override dynamic_cast co_await")
    language("csharp c# cs", objects + "using namespace int bool decimal string var async await sealed virtual override ref out yield record get set event internal is as foreach in lock")
    language("swift", objects + "struct var let func guard in defer where fileprivate open override mutating protocol extension typealias nil optional async throws await self associatedtype")
    language("dart", objects + "var const final library part mixin on late String bool num int double dynamic async await as is in override yield required factory get set")
    language("go golang", common + "func go range defer var fallthrough type nil map package import struct const select interface chan uint int string bool error", quotes = "\"'`")
    language("rust rs", common + "enum struct mut let pub fn match loop impl as in where unsafe mod move type self Self static ref dyn const async await extern trait use crate super", quotes = "\"")
    language("scala sc", objects + "def type val var package trait object lazy override match implicit given yield with sealed in forSome")
    language("php", objects + "function namespace use echo global fn var array as require include yield foreach trait instanceof", "#", cBlock)
    language("ruby rb", "if end unless do while for elsif else def class in case when true false nil module begin rescue return break next include require attr_reader attr_writer self yield super then until ensure raise", "#", null)
    language("bash sh shell zsh shellscript", "if then else elif fi for while do done until in function return break continue exit local export source declare echo printf test case esac set true false", "#", null, "\"'`")
    language("powershell ps1 pwsh", "param if else elseif switch foreach in return function for do try catch finally trap begin process end while break continue throw filter where-object get-item set-item write-host get-childitem write-output", "#", "<#" to "#>")
    language("sql mysql sqlite postgresql pgsql", "select all distinct from where by group order having insert into values update delete drop create alter table view set join inner outer left right full on as and or not null between union case when then else end exists with recursive true false primary key like in limit offset desc asc count sum max min index", "--", cBlock, "\"'`")
    language("lua", "local require for end in if while true false nil not and or then elseif repeat else function do break goto return until", "--", "--[[" to "]]")
    language("json", "true false null", "", null, "\"")
    language("jsonc json5", "true false null")
    language("yaml yml toml", "true false null yes no on off", "#", null)
    language("html htm xml xhtml svg", "", "", "<!--" to "-->")
    language("css scss sass less", "important inherit initial none unset auto block flex grid absolute relative fixed sticky solid transparent inline hidden media keyframes supports root var calc", "", cBlock)
    language("plain txt text plaintext", "", "", null, "")
}

private val generic = Grammar("fun val var class if else while in for return let const true false null def import from async await", "//", "/*" to "*/", "\"'", "auto")
private fun Char.word() = isLetterOrDigit() || this == '_'

internal fun syntaxTokens(code: String, language: String, token: (start: Int, end: Int, ink: Ink) -> Unit) {
    val grammar = grammars[language.trim().substringBefore(' ').lowercase()] ?: generic
    val name = grammar.name
    if (name == "plain") return
    val markup = name == "html"
    val css = name == "css"
    val dash = css || markup || name == "powershell" || name == "yaml"
    val block = grammar.block
    val triple = name == "python" || name == "kotlin" || name == "java" || name == "scala" || name == "dart"
    var i = 0
    var inTag = false
    var expectTag = false
    fun at(text: String) = code.startsWith(text, i)
    fun lineEnd(start: Int) = code.indexOf('\n', start).let { if (it < 0) code.length else it }
    while (i < code.length) {
        val start = i
        val ch = code[i]
        when {
            block != null && at(block.first) -> {
                val end = code.indexOf(block.second, i + block.first.length)
                i = if (end < 0) code.length else end + block.second.length
                token(start, i, Ink.COMMENT)
            }
            markup && ch == '<' -> { i++; inTag = true; expectTag = true }
            markup && ch == '>' -> { i++; inTag = false }
            markup && !inTag -> i++
            (grammar.line.isNotEmpty() && at(grammar.line)) || ((name == "php" || name == "css" && language != "css") && at("//")) ||
                (name == "auto" && ch == '#') -> {
                i = lineEnd(i)
                token(start, i, Ink.COMMENT)
            }
            ch in grammar.quoted -> {
                val multi = triple && code.getOrNull(i + 1) == ch && code.getOrNull(i + 2) == ch
                val end = if (multi) "$ch$ch$ch" else "$ch"
                i += end.length
                while (i < code.length) {
                    if (code[i] == '\\') { i = minOf(i + 2, code.length); continue }
                    if (at(end)) { i += end.length; break }
                    if (code[i] == '\n' && !multi && ch != '`' && name != "sql") break
                    i++
                }
                val key = (name == "json" || name == "jsonc" || name == "yaml") && code.getOrNull(i) == ':'
                token(start, i, if (key) Ink.NAME else Ink.STRING)
            }
            ch.isDigit() || (css && ch == '#') -> {
                i++
                while (i < code.length && (code[i].word() || code[i] == '.' ||
                    ((code[i] == '-' || code[i] == '+') && code[i - 1] in "eE"))) i++
                token(start, i, Ink.NUMBER)
            }
            ch.word() || (dash && ch == '-') || ch == '$' || ch == '@' -> {
                i++
                while (i < code.length && (code[i].word() || dash && code[i] == '-')) i++
                val word = code.substring(start, i)
                val next = code.getOrNull(i)
                val key = if (name == "sql" || name == "powershell" || name == "php") word.lowercase() else word
                val ink = when {
                    markup && expectTag -> Ink.KEYWORD
                    markup || ((css || name == "yaml") && next == ':') -> Ink.NAME
                    key in grammar.keywords -> Ink.KEYWORD
                    ch == '$' || ch == '@' || next == '(' || (css && code.getOrNull(start - 1) == '.') -> Ink.NAME
                    else -> null
                }
                expectTag = false
                if (ink != null) token(start, i, ink)
            }
            else -> i++
        }
    }
}

internal fun highlight(code: String, language: String = "") = buildAnnotatedString {
    append(code)
    // Limit Android's layout work on machine-generated or minified dumps; text/copy remain lossless.
    var count = 0
    syntaxTokens(code, language) { start, end, ink ->
        if (count++ < 3_000) addStyle(ink.style, start, end)
    }
}

/** Limit the paragraph Compose must measure at once. Prefer whole lines and never split a surrogate pair. */
internal fun codePageStarts(code: String): List<Int> = buildList {
    add(0)
    var lineCount = 0
    var lastBreak = 0
    var index = 0
    while (index < code.length) {
        if (code[index] == '\n') { lastBreak = index + 1; lineCount++ }
        index++
        if (index < code.length && (lineCount >= 120 || index - last() >= 10_000)) {
            val next = when {
                lastBreak > last() -> lastBreak
                code[index - 1].isHighSurrogate() && code[index].isLowSurrogate() -> index - 1
                else -> index
            }
            add(next)
            lineCount = 0
        }
    }
}

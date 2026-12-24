package dev.kento.data.net

import dev.kento.data.settings.ConnectionPresets
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.WebSettings
import dev.kento.data.tools.ToolLoop
import dev.kento.data.tools.localTools
import dev.kento.data.web.WebAccess
import dev.kento.data.web.publicPages
import dev.kento.data.web.webHttp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * One catalogue read and one two-round chat with a tool call against each real service whose key is in `.env`, through the
 * preset a user would pick. Free or the cheapest models only, so the whole run costs a fraction of a cent:
 * `$env:KENTO_LIVE='1'; .\gradlew.bat :data:testDebugUnitTest --tests '*ConnectionsLiveTest*'`.
 */
class ConnectionsLiveTest {
    private fun key(name: String): String = System.getenv(name)?.takeIf(String::isNotBlank) ?: listOf(File(".env"), File("../.env"))
        .firstOrNull(File::exists)?.readLines()?.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.trim().orEmpty()

    private class Service(val preset: String, val key: String, val pick: (List<ModelOption>) -> List<String>)

    private fun List<ModelOption>.ids(vararg preferred: String, more: (ModelOption) -> Boolean = { false }): List<String> =
        (preferred.filter { id -> any { it.id == id } } + filter { it.chatEligible() && it.available && more(it) }.map { it.id }).distinct().take(4)

    @Test fun realServicesListModelsStreamAndCallATool() = runBlocking {
        assumeTrue("set KENTO_LIVE=1 to run live requests", System.getenv("KENTO_LIVE") == "1")
        val services = listOf(
            Service("gemini", "GEMINI_API_KEY") { all -> all.ids("gemini-2.5-flash-lite", "gemini-2.5-flash") { "flash-lite" in it.id } },
            Service("groq", "GROQ_API_KEY") { all -> all.ids("openai/gpt-oss-20b", "llama-3.1-8b-instant") },
            Service("openrouter", "OPENROUTER_API_KEY") { all -> all.ids { it.id.endsWith(":free") && it.tools == true } },
            Service("refuseless", "REFUSELESS_API_KEY") { all -> all.ids("deepseek-v4.1-flash-abliterated") })
        val results = coroutineScope { services.filter { key(it.key).isNotEmpty() }.map { async { it.preset to check(it) } }.awaitAll() }
        assumeTrue("no keys in .env", results.isNotEmpty())
        results.forEach { (name, result) -> println("live $name: $result") }
        assertTrue(results.joinToString("\n"), results.all { it.second.startsWith("ok") })
    }

    /** One query per paid search engine that has a key, through the chain of the app; each spends one request of its plan. */
    @Test fun searchEnginesWithAKeyReturnPages() = runBlocking {
        assumeTrue("set KENTO_LIVE=1 to run live requests", System.getenv("KENTO_LIVE") == "1")
        val engines = listOf<Pair<String, (String) -> WebSettings>>(
            "TAVILY_KEY" to { WebSettings(tavilyKey = it) }, "BRAVE_KEY" to { WebSettings(braveKey = it) },
            "SERPER_KEY" to { WebSettings(serperKey = it) }, "EXA_KEY" to { WebSettings(exaKey = it) })
            .mapNotNull { (name, settings) -> key(name).takeIf(String::isNotEmpty)?.let { name to settings(it) } }
        assumeTrue("no search keys in .env", engines.isNotEmpty())
        val results = coroutineScope { engines.map { (name, web) -> async {
            val access = WebAccess(webHttp, publicPages, duckBrowser = { _, _ -> error("not needed") })
            name to try { "ok, pages " + access.search(web, "Lighthouse of Alexandria history").also { check(it.isNotEmpty()) }.size }
                catch (e: Exception) { "failed: ${friendlyError(e)}" }
        } }.awaitAll() }
        results.forEach { (name, result) -> println("live search $name: $result") }
        assertTrue(results.joinToString("\n"), results.all { it.second.startsWith("ok") })
    }

    private suspend fun check(service: Service): String = try {
        val api = Provider()
        val account = ConnectionPresets.get(service.preset).create("live").copy(apiKey = key(service.key))
        val catalog = api.models(account)
        val candidates = service.pick(catalog)
        // A free model may be out of capacity at the moment; the next one answers for the connection.
        candidates.asSequence().map { model -> runBlocking { chat(api, account.copy(model = model, catalog = catalog), model) } }
            .firstOrNull { it.startsWith("ok") }?.plus(", models ${catalog.size}") ?: "no answer from $candidates of ${catalog.size}"
    } catch (e: Exception) { "failed: ${friendlyError(e)}" }

    private suspend fun chat(api: Provider, s: dev.kento.data.settings.Settings, model: String): String = try {
        val meter = UsageMeter()
        val calculator = localTools().filter { it.name == "calculate" }
        val out = withContext(meter) {
            ToolLoop(api).stream(s, listOf(Turn("user", "Call the calculate tool with 1234*567, then reply with the number it returns.")),
                calculator).toList()
        }
        val answer = out.filter { !it.thinking }.joinToString("") { it.text }.filter(Char::isDigit)
        val usage = meter.value
        if ("699678" in answer && usage.requests >= 2) "ok $model, requests ${usage.requests}, in ${usage.input}, out ${usage.output}, " +
            "≈$" + "%.6f".format(java.util.Locale.US, usage.cost) else "$model: unexpected answer after ${usage.requests} requests"
    } catch (e: Exception) { "$model: ${friendlyError(e)}" }
}

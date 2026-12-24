package dev.kento.data.tools

import dev.kento.core.text.tr
import dev.kento.data.net.validBase
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable
data class McpTool(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val readOnly: Boolean = false,
    val enabled: Boolean = false
)

@Serializable
data class McpServer(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val label: String,
    val headers: Map<String, String> = emptyMap(),
    val enabled: Boolean = false,
    val tools: List<McpTool> = emptyList(),
    val oauth: McpToken? = null
) {
    /** A per-server namespace, also disambiguating punctuation and truncated long tool names. */
    fun qualified(tool: McpTool): String {
        val readable = tool.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(35)
        return "mcp_${digest(id + "|" + url).take(10)}_${readable}_${digest(tool.name).take(10)}"
    }
    fun secrets(): List<String> = headers.values.flatMap {
        if (it.startsWith("Bearer ", ignoreCase = true)) listOf(it, it.drop(7).trim()) else listOf(it)
    } +
        listOfNotNull(oauth?.accessToken)

    /** A different identity may have different permissions, even at the same URL. Fetch a fresh tool list. */
    fun withAuthorization(headers: Map<String, String> = this.headers, oauth: McpToken? = this.oauth): McpServer =
        if (headers == this.headers && oauth == this.oauth) this
        else copy(headers = headers, oauth = oauth, enabled = false, tools = emptyList())
    fun validate() {
        require(id.isNotBlank() && label.length in 1..80 && url.length in 1..2048 && validBase(url))
        val address = url.toHttpUrl()
        if (headers.isNotEmpty() || oauth != null)
            require(address.isHttps || address.host in setOf("localhost", "127.0.0.1", "::1"))
        require(headers.size <= 12 && headers.keys.distinctBy { it.lowercase() }.size == headers.size)
        for ((key, value) in headers) {
            require(key.matches(Regex("[A-Za-z0-9_-]{1,80}")) && value.length in 1..8192 && value.all { it in ' '..'~' })
            require(key.lowercase() !in reserved && !key.startsWith("mcp-", true) && !key.startsWith("proxy-", true))
        }
        if (oauth != null) {
            require(headers.keys.none { it.equals("Authorization", true) })
            require(oauth.resource == url.toHttpUrl().toString())
        }
    }
    private companion object {
        val reserved = setOf("host", "accept", "connection", "content-type", "content-length", "cookie", "transfer-encoding",
            "origin", "ssl-client-cert", "forwarded", "upgrade", "trailer", "expect", "te", "accept-encoding")
    }
}

private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    .take(6).joinToString("") { "%02x".format(it) }

private val transport = OkHttpClient.Builder()
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    .callTimeout(30, TimeUnit.SECONDS).build()
private const val MCP_VERSION = "2025-11-25"
private const val MAX_PACKET = 1024L * 1024
private val jsonType = "application/json; charset=utf-8".toMediaType()

/** Streamable HTTP client for one explicitly configured endpoint. No executable transports or server-initiated tools. */
class McpClient(private val server: McpServer, private val client: OkHttpClient = transport) {
    private val lock = Mutex()
    private var initialized = false
    private var session: String? = null
    private var protocol = MCP_VERSION
    private var counter = 0

    private fun request(): Request.Builder {
        server.validate()
        return Request.Builder().url(server.url).apply {
            server.headers.forEach { (name, value) -> header(name, value) }
            server.oauth?.let {
                if (it.until <= System.currentTimeMillis()) throw IOException("MCP authorization expired")
                header("Authorization", "Bearer " + it.accessToken)
            }
            header("Accept", "application/json, text/event-stream")
            if (initialized) header("MCP-Protocol-Version", protocol)
            session?.let { header("MCP-Session-Id", it) }
        }
    }

    private suspend fun initialize() {
        if (initialized) return
        session = null
        val reply = rpc("initialize", buildJsonObject {
            put("protocolVersion", MCP_VERSION)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") { put("name", "Kento"); put("version", "1.0") }
        })
        protocol = reply.text("protocolVersion")?.takeIf { it in setOf(MCP_VERSION, "2025-06-18", "2025-03-26") }
            ?: throw IOException("Unsupported MCP version")
        initialized = true
        try { rpc("notifications/initialized", null) }
        catch (e: Exception) { initialized = false; throw e }
    }

    suspend fun listTools(): List<McpTool> = lock.withLock {
        initialize()
        val found = linkedMapOf<String, McpTool>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        var bytes = 0
        do {
            val result = rpc("tools/list", buildJsonObject { cursor?.let { put("cursor", it) } })
            val tools = result["tools"] as? JsonArray ?: throw IOException("MCP did not list tools")
            for (item in tools) {
                bytes += item.toString().toByteArray().size
                require(bytes <= 256 * 1024 && found.size < 128)
                val obj = item.jsonObject
                val original = obj.text("name") ?: throw IOException("Missing MCP tool name")
                require(original.length <= 128 && original.none { it.isISOControl() } && original !in found)
                val input = obj["inputSchema"]?.jsonObject ?: throw IOException("Missing tool schema")
                require(input.text("type") == "object")
                val hints = obj["annotations"] as? JsonObject
                val read = (hints?.get("readOnlyHint") as? JsonPrimitive)?.booleanOrNull == true &&
                    (hints?.get("destructiveHint") as? JsonPrimitive)?.booleanOrNull != true
                found[original] = McpTool(original, obj.text("description").orEmpty().take(1600), input, read)
            }
            cursor = result.text("nextCursor")
            if (cursor != null) require(seen.size < 12 && seen.add(cursor))
        } while (cursor != null)
        found.values.toList()
    }

    suspend fun call(tool: McpTool, args: JsonObject): String = lock.withLock {
        require(server.enabled && tool.enabled && tool in server.tools)
        require(args.toString().length <= 65_536)
        initialize()
        // Never replay a tool call. A dropped connection may have happened after the external action.
        val result = rpc("tools/call", buildJsonObject { put("name", tool.name); put("arguments", args) })
        if ((result["isError"] as? JsonPrimitive)?.booleanOrNull == true) throw ToolRefusal("MCP tool returned an error")
        val text = result["structuredContent"]?.toString() ?: (result["content"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }.filter { it.text("type") == "text" }
            .joinToString("\n") { it.text("text").orEmpty() }
        server.secrets().filter(String::isNotBlank).fold(text) { body, key -> body.replace(key, "[redacted]") }
            .ifBlank { "No text returned" }.take(24_000)
    }

    fun chatTool(spec: McpTool): ChatTool = object : ChatTool {
        override val name = server.qualified(spec)
        override val writes = !spec.readOnly
        override val source = server.url.toHttpUrl().let { url ->
            val host = if (url.isHttps && url.port == 443 || !url.isHttps && url.port == 80) url.host else "${url.host}:${url.port}"
            "$host / ${spec.name}"
        }
        override val schema = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name)
                put("description", spec.description.ifBlank { spec.name })
                put("parameters", spec.inputSchema)
            }
        }
        override fun status(args: JsonObject) = tr("Вызов: {0}", source)
        override suspend fun run(args: JsonObject) = ToolOutput(call(spec, args))
    }

    private suspend fun rpc(method: String, params: JsonObject?): JsonObject {
        val id = if (params == null) null else ++counter
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            id?.let { put("id", it) }
            put("method", method)
            params?.let { put("params", it) }
        }
        val request = request().post(payload.toString().toRequestBody(jsonType)).build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(IOException("MCP connection interrupted"))
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use { res ->
                            if (res.code == 404) { session = null; initialized = false }
                            if (!res.isSuccessful) throw IOException("MCP HTTP ${res.code}")
                            if (method == "initialize") session = res.header("MCP-Session-Id")?.also { value ->
                                require(value.length in 1..512 && value.all { it in '!'..'~' })
                            }
                            if (id == null) JsonObject(emptyMap()) else {
                                val packet = readPacket(res.body ?: throw IOException("Empty MCP response"), id)
                                if (packet["error"] != null) throw IOException("MCP RPC error")
                                packet["result"] as? JsonObject ?: throw IOException("Malformed MCP result")
                            }
                        }
                        continuation.resume(result)
                    } catch (e: Exception) {
                        continuation.resumeWithException(if (e is IOException) e else IOException("Invalid MCP response"))
                    }
                }
            })
        }
    }

    private fun readPacket(body: ResponseBody, id: Int): JsonObject {
        val source = body.source()
        fun packet(raw: String): JsonObject? {
            val obj = Json.parseToJsonElement(raw) as? JsonObject ?: return null
            return obj.takeIf { it.text("jsonrpc") == "2.0" && it["id"] == JsonPrimitive(id) && "method" !in it }
        }
        if (body.contentType()?.subtype != "event-stream") {
            if (source.request(MAX_PACKET + 1)) throw IOException("MCP message too large")
            return packet(source.readUtf8()) ?: throw IOException("Wrong MCP response ID")
        }
        var left = MAX_PACKET
        val event = StringBuilder()
        while (left > 0 && !source.exhausted()) {
            val line = source.readUtf8LineStrict(left)
            left -= line.toByteArray().size + 1
            if (line.isBlank()) {
                if (event.isNotEmpty()) packet(event.toString())?.let { return it }
                event.clear()
            } else if (line.startsWith("data:")) event.appendLine(line.substring(5).trimStart())
        }
        throw IOException("MCP stream ended without a result")
    }
}

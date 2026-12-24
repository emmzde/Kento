package dev.kento.llm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Per connection, never a JVM-wide authenticator. Stored only with encrypted credentials. */
@Serializable
data class ConnectionProxy(
    val type: String = "http",
    val host: String = "",
    val port: Int = 8080,
    val username: String = "",
    val password: String = ""
) {
    fun validate() {
        require(type in setOf("http", "socks5"))
        require(host.isNotBlank() && host.none { it.isWhitespace() || it in "/@?#\\" } && port in 1..65535)
        require(username.toByteArray().size <= 255 && password.toByteArray().size <= 255)
    }

    override fun toString() = "ConnectionProxy($type, ***)"
}

@Serializable
data class Evidence(
    val source: String = "manual",
    val at: Long = 0,
    val confidence: Double = 1.0,
    val note: String = "",
    val expiresAt: Long? = null
)

/**
 * Only the paths belong here. The origin and credentials always come from a locally edited connection.
 * Empty/null fields leave protocol defaults alone. A connection may override this for individual model IDs.
 */
@Serializable
data class Compatibility(
    val protocol: String = "auto",
    val chatPath: String = "",
    val modelsPath: String = "",
    val balancePath: String = "",
    val authHeader: String = "",
    val authPrefix: String? = null,
    val authQuery: String = "",
    val headers: Map<String, String> = emptyMap(),
    val toolMode: String = "native",
    val toolChoice: String = "auto",
    val reasoning: String = "auto",
    val streamOptions: Boolean? = null,
    val stream: Boolean = true,
    val timeoutSeconds: Int = 120,
    val outputField: String = "",
    val systemRole: String = "system",
    val mergeRoles: Boolean = false,
    val maxImages: Int? = null,
    val reasoningField: String = "",
    val reasoningTags: List<String> = listOf("<think>", "</think>"),
    val replay: String = "auto",
    val reasoningLevels: Map<String, JsonObject> = emptyMap(),
    val usageFields: Map<String, String> = emptyMap(),
    val currency: String = "",
    val omit: Set<String> = emptySet(),
    val rename: Map<String, String> = emptyMap(),
    val extra: JsonObject = JsonObject(emptyMap()),
    val errors: Map<String, String> = emptyMap(),
    val engine: String = "",
    /** Extra read-only gateway metadata, configured locally. Nothing is probed by trial and error. */
    val pricingPath: String = "",
    val group: String = "",
    val quotaPerUnit: Double? = null,
    val autoTune: Boolean = true,
    val evidence: Map<String, Evidence> = emptyMap(),
    val models: Map<String, JsonObject> = emptyMap()
) {
    fun validate(): Compatibility {
        require(protocol in protocols && reasoning in thinkingStyles && toolMode in setOf("native", "text", "off"))
        require(systemRole in setOf("system", "user", "developer"))
        require(replay in setOf("auto", "never", "tools", "always", "signed"))
        require(toolChoice in setOf("auto", "none", "name", "required", "omit", "legacy"))
        require(timeoutSeconds in 5..600 && (maxImages == null || maxImages in 0..128))
        require(reasoningTags.size == 2 && reasoningTags.all { it.length in 1..48 } && reasoningTags[0] != reasoningTags[1])
        require(engine.length <= 64 && group.length <= 128 && (engine + group).none { it.isISOControl() })
        require(quotaPerUnit == null || quotaPerUnit.isFinite() && quotaPerUnit > 0)
        for (path in listOf(modelsPath, chatPath, balancePath, pricingPath)) if (path.isNotBlank()) checkPath(path)
        if (authHeader.isNotEmpty()) checkHeader(authHeader)
        require(authPrefix?.all { it.code in 32..126 } != false)
        if (authQuery.isNotEmpty()) require(field.matches(authQuery) && authHeader.isBlank())
        require(headers.size <= 32)
        headers.forEach { (key, value) ->
            checkHeader(key)
            require(value.length <= 4096 && value.all { it.code in 32..126 })
        }
        require(listOfNotNull(outputField.ifBlank { null }, reasoningField.ifBlank { null }).all(field::matches))
        require(omit.none { it in structural } && omit.all(field::matches))
        require(rename.all { (k, v) -> k !in structural && v !in structural && field.matches(k) && field.matches(v) })
        require(outputField !in structural)
        require((reasoningLevels.values + listOf(extra)).none { obj -> obj.keys.any { it in structural } })
        require(usageFields.values.all { it.length in 1..100 && it.split('.').all(field::matches) })
        require(currency.length <= 12 && currency.none { it.isISOControl() })
        require(errors.size <= 64 && errors.all { (key, value) -> key.length in 3..200 &&
            (value in setOf("stop", "retry") || value.startsWith("omit:") && field.matches(value.removePrefix("omit:"))) })
        require(evidence.values.all { it.confidence in 0.0..1.0 && it.note.length <= 300 })
        require(models.size <= 512 && models.values.none { "models" in it || "headers" in it })
        return this
    }

    fun forModel(model: String): Compatibility {
        val flat = copy(models = emptyMap())
        val local = models[model] ?: return flat.validate()
        val fields = json.encodeToJsonElement(flat).jsonObject + local
        return json.decodeFromJsonElement<Compatibility>(JsonObject(fields)).validate()
    }

    /** Header values are deliberately local-only, regardless of header name. */
    fun toJson(): String {
        val clean = copy(headers = emptyMap()).validate()
        clean.models.keys.forEach(clean::forModel)
        val safe = json.encodeToJsonElement(clean).jsonObject
        require(!hasSecret(safe)) { "Remove credentials before exporting" }
        return json.encodeToString(safe)
    }

    /** Export only declarative data. Remove local headers and credentials even from nested manual JSON. */
    fun withoutSecrets(privateValues: Collection<String>): Compatibility {
        val values = privateValues.map(String::trim).filter(String::isNotEmpty).distinct()
        fun sensitive(value: String) = secretValue.containsMatchIn(value) ||
            values.any { value == it || it.length >= 6 && value.contains(it) }
        fun clean(node: JsonElement): JsonElement? = when (node) {
            is JsonObject -> buildJsonObject {
                for ((key, value) in node) {
                    if (secretField.matches(key) || sensitive(key)) continue
                    clean(value)?.let { put(key, it) }
                }
            }
            is JsonArray -> JsonArray(node.mapNotNull(::clean))
            is JsonPrimitive -> node.takeUnless { it.isString && sensitive(it.content) }
        }
        val tree = requireNotNull(clean(json.encodeToJsonElement(copy(headers = emptyMap()))))
        return fromJson(json.encodeToString(tree))
    }

    override fun toString() = "Compatibility($protocol, $toolMode)"

    companion object {
        private val json = Json { prettyPrint = true; encodeDefaults = true }
        private val field = Regex("[a-zA-Z_][a-zA-Z_0-9-]{0,79}")
        private val reservedHeaders = setOf("host", "connection", "content-length", "transfer-encoding",
            "cookie", "proxy-authorization", "proxy-authenticate", "upgrade", "forwarded", "x-forwarded-host")
        private val structural = setOf("model", "stream", "messages", "input", "contents", "system",
            "systemInstruction", "tools", "tool_choice", "toolConfig", "store", "webhook", "callback", "callback_url")
        private val protocols = setOf("auto", "chat", "responses", "anthropic", "gemini", "ollama")
        private val thinkingStyles = setOf("auto", "effort", "thinking", "enable_thinking", "reasoning",
            "template", "think", "none", "always", "budget")
        private val secretField = Regex("""(?i)^(?:api[_-]?key|x-api-key|access_token|authorization|password|secret|token|cookie)$""")
        private val secretValue = Regex("""(?i)\b(?:Bearer\s+[^\s]+|(?:sk-|abl_|AIza)[a-zA-Z0-9._-]{9,})""")

        private fun hasSecret(element: JsonElement): Boolean = when (element) {
            is JsonArray -> element.any(::hasSecret)
            is JsonObject -> element.any { (k, v) -> secretField.matches(k) || hasSecret(v) }
            is JsonPrimitive -> secretValue.containsMatchIn(element.content)
        }

        fun fromJson(raw: String): Compatibility {
            require(raw.length <= 256 * 1024)
            val obj = json.parseToJsonElement(raw).jsonObject
            require(!hasSecret(obj))
            val profile = json.decodeFromJsonElement<Compatibility>(obj).validate()
            require(profile.headers.isEmpty()) { "Set connection headers locally" }
            profile.models.keys.forEach(profile::forModel)
            return profile
        }

        private fun checkHeader(name: String) {
            require(field.matches(name) && name.lowercase() !in reservedHeaders)
        }
    }
}

private fun checkPath(path: String) {
    require(path.length < 1024 && !path.startsWith("//") && path.none { it in "?#\\%" || it.isWhitespace() || it.isISOControl() })
    require(path.split('/').none { it == ".." || it == "." })
    require("://" !in path && !Regex("^[a-zA-Z]+:").containsMatchIn(path))
}

/** No remote cleartext HTTP, URL credentials, query parameters or fragments in a base URL. */
fun validBaseUrl(raw: String): Boolean {
    if (raw.any { it == '\\' || it.isISOControl() }) return false
    val url = raw.trim().toHttpUrlOrNull() ?: return false
    return (url.isHttps || localAddress(url.host)) && url.username.isEmpty() && url.password.isEmpty() &&
        url.query == null && url.fragment == null
}

fun localAddress(host: String): Boolean {
    if (host == "localhost" || host == "::1") return true
    val octets = host.split('.').map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return false }
    if (octets.size != 4) return false
    return octets[0] in listOf(10, 127) || octets[0] == 192 && octets[1] == 168 || octets[0] == 172 && octets[1] in 16..31
}

fun normalizeBaseUrl(raw: String, protocol: String = "chat"): String {
    val value = raw.trim().trimEnd('/')
    require(validBaseUrl(value))
    val base = value.removeSuffix("/chat/completions").removeSuffix("/responses").removeSuffix("/messages")
        .removeSuffix("/models")
    val parsed = requireNotNull(base.toHttpUrlOrNull())
    return when {
        protocol == "ollama" -> base.removeSuffix("/api/chat").removeSuffix("/api/tags").removeSuffix("/api")
        parsed.encodedPath != "/" -> base
        protocol == "gemini" -> "$base/v1beta"
        else -> "$base/v1"
    }
}

fun endpoint(origin: String, path: String, model: String = ""): HttpUrl {
    require(validBaseUrl(origin))
    checkPath(path)
    val base = requireNotNull(origin.trim().trimEnd('/').toHttpUrlOrNull())
    val builder = base.newBuilder()
    for (segment in path.trim('/').split('/')) {
        require(segment.isNotEmpty())
        val part = segment.replace("{model}", model)
        require(part != "." && part != "..")
        builder.addPathSegment(part)
    }
    val url = builder.build()
    require(url.host == base.host && url.scheme == base.scheme && url.port == base.port)
    return url
}

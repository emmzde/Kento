package dev.kento.data.tools

import dev.kento.data.net.validBase
import dev.kento.data.web.webFetch
import dev.kento.data.web.webHttp
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** Kept only in the encrypted profile; access is bound to the exact resource URL. */
@Serializable
data class McpToken(val resource: String, val accessToken: String, val until: Long)

/**
 * OAuth for a pre-registered public client. Only the issuer the person supplied can receive the verifier.
 * A PKCE request lives in memory, expires after five minutes and can be redeemed once.
 */
class McpOAuth private constructor(
    val authorization: String,
    private val verifier: String,
    private val state: String,
    private val clientId: String,
    private val issuer: String,
    private val endpoint: HttpUrl,
    private val resource: String,
    private val redirect: String,
    private val expires: Long
) {
    private val consumed = AtomicBoolean()
    suspend fun exchange(callback: String): McpToken {
        val uri = URI(callback)
        require(uri.toString().substringBefore('?') == redirect && uri.rawFragment == null)
        val args = ("https://callback.invalid/?" + uri.rawQuery.orEmpty()).toHttpUrl()
        require(args.queryParameterValues("state").singleOrNull() == state)
        require("iss" !in args.queryParameterNames || args.queryParameterValues("iss").singleOrNull() == issuer)
        require(System.nanoTime() <= expires && consumed.compareAndSet(false, true))
        val code = requireNotNull(args.queryParameterValues("code").singleOrNull())
        require(!code.isBlank() && code.length <= 4096 && args.queryParameter("error") == null)
        val form = FormBody.Builder()
            .add("client_id", clientId).add("grant_type", "authorization_code").add("code", code)
            .add("code_verifier", verifier).add("redirect_uri", redirect).add("resource", resource).build()
        val response = webFetch(webHttp, Request.Builder().url(endpoint).post(form).build(), 64_000)
        require(!response.redirect)
        val data = Json.parseToJsonElement(response.text()).jsonObject
        require(data.text("token_type").equals("Bearer", ignoreCase = true))
        val token = requireNotNull(data.text("access_token"))
        require(token.length <= 8192 && token.all { it in '!'..'~' })
        val seconds = (data["expires_in"] as? JsonPrimitive)?.longOrNull
        val until = seconds?.let { System.currentTimeMillis() + it.coerceIn(0L, 31_536_000L) * 1000 } ?: Long.MAX_VALUE
        return McpToken(resource, token, until)
    }

    companion object {
        private val random = SecureRandom()
        private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private fun nonce() = encode(ByteArray(32).also { random.nextBytes(it) })
        private fun origin(url: HttpUrl) = url.newBuilder().encodedPath("/").query(null).fragment(null).build()

        suspend fun begin(serverUrl: String, authorizationServer: String, clientId: String, redirect: String,
            scope: String = ""): McpOAuth {
            require(validBase(serverUrl) && validBase(authorizationServer) && clientId.isNotBlank())
            val issuer = authorizationServer.trimEnd('/')
            val auth = issuer.toHttpUrl()
            val resource = serverUrl.toHttpUrl().toString()
            // Only loopback development servers may use HTTP, never a LAN or Internet target.
            for (url in listOf(auth, resource.toHttpUrl()))
                require(url.isHttps || url.host in setOf("localhost", "::1", "127.0.0.1"))
            val metadata = auth.newBuilder().encodedPath("/.well-known/oauth-authorization-server" +
                auth.encodedPath.trimEnd('/')).build()
            val response = webFetch(webHttp, Request.Builder().url(metadata).build(), 64_000)
            require(!response.redirect)
            val doc = Json.parseToJsonElement(response.text()).jsonObject
            require(doc.text("issuer")?.trimEnd('/') == issuer)
            require((doc["code_challenge_methods_supported"] as? JsonArray)?.contains(JsonPrimitive("S256")) == true)
            fun endpoint(key: String): HttpUrl = requireNotNull(doc.text(key)).toHttpUrl().also {
                require(origin(it) == origin(auth) && it.query == null && it.fragment == null)
            }
            val verifier = nonce()
            val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
            val state = nonce()
            val address = endpoint("authorization_endpoint").newBuilder().apply {
                addQueryParameter("response_type", "code")
                addQueryParameter("client_id", clientId)
                addQueryParameter("redirect_uri", redirect)
                addQueryParameter("resource", resource)
                addQueryParameter("state", state)
                addQueryParameter("code_challenge_method", "S256")
                addQueryParameter("code_challenge", challenge)
                if (scope.isNotBlank()) addQueryParameter("scope", scope)
            }.build().toString()
            return McpOAuth(address, verifier, state, clientId, issuer, endpoint("token_endpoint"),
                resource, redirect, System.nanoTime() + 300_000_000_000L)
        }
    }
}

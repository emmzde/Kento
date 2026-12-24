package dev.kento.data.net

import dev.kento.data.settings.ImageEndpoint
import dev.kento.data.settings.OPENUNCENSORED_URL
import dev.kento.data.settings.REFUSELESS_URL
import dev.kento.data.settings.Settings
import dev.kento.llm.Adapter
import dev.kento.llm.Credit
import dev.kento.llm.endpoint
import dev.kento.llm.dashboardBalance
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** A key's remaining allowance in the unit the provider reports. */
data class Balance(val amount: Double, val currency: String = "USD", val spent: Double? = null)

private fun Credit.asBalance() = Balance(amount, unit, spent)

class BalanceProbe(client: OkHttpClient, private val textBase: () -> String = { REFUSELESS_URL },
    private val imageBase: () -> String = { OPENUNCENSORED_URL }) {
    private val quick = client.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()

    suspend fun text(s: Settings): Balance? {
        val url = if (s.provider == "refuseless" && s.baseUrl == REFUSELESS_URL) textBase() else s.baseUrl
        return fetch(s, url)
    }

    suspend fun images(endpoint: ImageEndpoint): Balance? {
        if (!endpoint.configured) return null
        val url = if (endpoint.provider == "openuncensored" && endpoint.baseUrl == OPENUNCENSORED_URL)
            imageBase() else endpoint.baseUrl
        return fetch(Settings(id = endpoint.connectionId, baseUrl = url, provider = endpoint.provider,
            apiKey = endpoint.apiKey, proxy = endpoint.proxy), url)
    }

    private suspend fun fetch(s: Settings, address: String): Balance? {
        if (s.needsReview || s.apiKey.isBlank() || !validBase(address)) return null
        val adapter = Adapter(s.provider, s.compatibility.forModel(s.model))
        val profile = adapter.profile
        val explicitGateway = profile.engine in setOf("oneapi", "newapi", "litellm")
        val path = when (s.provider) {
            "refuseless", "openuncensored" -> "credits"
            "deepseek" -> "user/balance"
            // /credits requires a management key. Only read the user key's own limit here.
            "openrouter" -> "key"
            else -> profile.balancePath.ifBlank { when (profile.engine) {
                "oneapi" -> "v1/dashboard/billing/subscription"
                "newapi" -> "api/usage/token/"
                "litellm" -> "key/info"
                else -> return null
            } }
        }
        val root = if (s.provider == "deepseek" || explicitGateway)
            address.trimEnd('/').removeSuffix("/v1") else address
        return try {
            val http = quick.forConnection(s.proxy)
            suspend fun get(relative: String): JsonElement {
                val url = endpoint(root, relative).let {
                    if (relative.endsWith('/')) it.newBuilder().addPathSegment("").build() else it
                }
                val req = authenticated(url, adapter, s.apiKey).header("Accept", "application/json").build()
                return http.fetchJson(req, s, profile, limit = 65_536)
            }
            val value = get(path)
            val result = if (path.trim('/').endsWith("dashboard/billing/subscription")) {
                val usagePath = path.trimEnd('/').removeSuffix("subscription") + "usage"
                dashboardBalance(value, get(usagePath), profile)
            } else adapter.balance(value)
            result?.asBalance()?.also { if (explicitGateway) RequestHistory.observeBalance(s, it) }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }
}

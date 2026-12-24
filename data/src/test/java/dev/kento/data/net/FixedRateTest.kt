package dev.kento.data.net

import dev.kento.data.settings.Settings
import dev.kento.llm.Adapter
import dev.kento.llm.Compatibility
import dev.kento.llm.ModelInfo
import dev.kento.llm.withGatewayPricing
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class FixedRateTest {
    @Test fun fixedGatewayPricesAreNeverMistakenForFreeModels() {
        val p = Compatibility(engine = "newapi", currency = "USD", group = "demo")
        val rates = Json.parseToJsonElement("""{"group_ratio":{"demo":0.5},"data":[
            {"model_name":"flat","quota_type":1,"model_price":0.02,"enable_groups":["demo"]},
            {"model_name":"custom","quota_type":1,"model_price":0.01,"billing_expr":"custom"}]}""")
        val options = withGatewayPricing(listOf(ModelInfo("flat"),ModelInfo("custom")), rates, p)
            .map { it.option("custom") }
        assertEquals(0.01, options[0].pricePerRequest!!, 1e-10)
        assertNull(options[1].pricePerRequest)
        val s = Settings(apiKey = "fixture", provider = "custom", model = "flat",
            baseUrl = "https://fixture.invalid/v1", catalog = options)
        assertNull(Provider().probeEstimate(s)) // 12 calls × $0.01 exceeds $0.05 even if tokens are free
        assertEquals(0.01, priced(Reported(2000, 80, 0, 0), options[0], 0, 0).cost, 1e-10)
        assertEquals(0.03, priced(Reported(2000, 80, 0, 0, charged = 0.03), options[0], 0, 0).cost, 1e-10)
    }

    @Test fun tokenAndRequestFeesCanCoexist() {
        val raw = Json.parseToJsonElement("""{"data":[{"id":"model","pricing":{
            "request":"0.002","prompt":"0.000001","completion":"0.000003"}}]}""")
        val option = Adapter("openrouter").models(raw).single().option("openrouter")
        assertEquals(0.002, option.pricePerRequest!!, 1e-10)
        val s = Settings(apiKey = "fixture", provider = "openrouter", model = option.id, catalog = listOf(option))
        assertEquals(0.036, Provider().probeEstimate(s)!!, 1e-10)
        assertEquals(0.00204, priced(Reported(10, 10, 0, 0), option, 0, 0).cost, 1e-10)
    }
}

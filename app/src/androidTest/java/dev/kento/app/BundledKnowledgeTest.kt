package dev.kento.app

import dev.kento.data.settings.KnowledgeBase
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.Settings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Read the packaged asset, not a copy on the build machine. No network or accounts. */
class BundledKnowledgeTest {
    @Test fun exactRatesAndUnpricedAliasesSurviveAndroidPackaging() = runBlocking {
        val official = Settings(provider = "openai")
        val known = KnowledgeBase.enrich(official, listOf(ModelOption("gpt-4o"))).single()
        assertTrue(KnowledgeBase.version(), known.contextLength != null && known.priceIn != null)
        assertTrue(known.sources.containsKey("priceIn"))
        val userPrice = KnowledgeBase.enrich(official, listOf(ModelOption("gpt-4o", priceIn = 0.125))).single()
        assertEquals(0.125, userPrice.priceIn!!, 0.00001)
        val hosted = KnowledgeBase.enrich(Settings(provider = "custom"), listOf(
            ModelOption("openai/gpt-4o"), ModelOption("unlisted-test/model-987")))
        assertNull(hosted[0].priceIn)
        assertNull(hosted[0].priceOut)
        assertNull(hosted[1].contextLength)
        assertNull(hosted[1].priceIn)
    }
}

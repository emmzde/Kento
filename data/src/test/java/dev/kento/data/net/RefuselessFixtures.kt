package dev.kento.data.net

import dev.kento.data.settings.ModelOption
import dev.kento.llm.Adapter
import dev.kento.llm.LlmRequest
import dev.kento.llm.ProtocolFailure
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.BufferedSource

/** Recorded and hand-made Refuseless answers read by the adapter the app itself uses, without a server. */
internal fun readStream(source: BufferedSource): List<Delta> = buildList {
    try { Adapter("refuseless").stream(LlmRequest("", emptyList()), source) { event -> event.delta()?.let(::add) } }
    catch (failure: ProtocolFailure) { throw failure.userIssue() }
}

/** The usage the adapter takes from one [packet] of a stream. */
internal fun usageOf(packet: String): Reported? =
    readStream(Buffer().writeUtf8("data: " + packet.replace("\n", "") + "\n\ndata: [DONE]\n\n")).mapNotNull { it.usage }.singleOrNull()

internal fun modelCatalog(raw: String): List<ModelOption> =
    try { Adapter("refuseless").models(Json.parseToJsonElement(raw)).map { it.option("refuseless") } }
    catch (failure: ProtocolFailure) { throw failure.userIssue() }

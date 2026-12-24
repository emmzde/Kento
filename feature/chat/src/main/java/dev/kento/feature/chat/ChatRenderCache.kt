package dev.kento.feature.chat

import androidx.compose.runtime.*

/** Access-ordered, bounded by entries or bytes. A late parser result cannot resurrect a closed chat. */
internal class RenderCache<K : Any, V : Any>(
    private val limit: Int,
    private val weight: (K, V) -> Int = { _, _ -> 1 }
) {
    private val entries = LinkedHashMap<K, V>(16, .75f, true)
    private var total = 0
    private var closed = false

    @Synchronized fun get(key: K): V? = entries[key]

    @Synchronized fun put(key: K, value: V) {
        if (closed) return
        entries.remove(key)?.let { total -= weight(key, it) }
        val cost = weight(key, value)
        if (cost !in 1..limit) return
        while (total > limit - cost) {
            val first = entries.entries.first()
            total -= weight(first.key, first.value)
            entries.remove(first.key)
        }
        entries[key] = value
        total += cost
    }

    @Synchronized fun close() {
        closed = true
        entries.clear()
        total = 0
    }
}

internal class ChatRenderCache {
    val renderer = DiagramRenderer()
    val parsed = RenderCache<Pair<String, Float>, Rendered>(64)
    val diagrams = RenderCache<String, DiagramResult>(18 * 1024 * 1024) { code, result ->
        code.length * 2 + (result.bitmap?.allocationByteCount ?: 1024)
    }
    fun close() {
        parsed.close()
        diagrams.close()
        renderer.close()
    }
}

internal val LocalChatRenderCache = staticCompositionLocalOf<ChatRenderCache?> { null }

/** Rows share one renderer, parse trees and images until the chat page leaves the composition. */
@Composable
internal fun ChatRenderScope(chat: String, content: @Composable () -> Unit) = key(chat) {
    val cache = remember { ChatRenderCache() }
    DisposableEffect(cache) { onDispose { cache.close() } }
    CompositionLocalProvider(LocalChatRenderCache provides cache, content = content)
}

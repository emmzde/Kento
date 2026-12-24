package dev.kento.feature.chat

import android.content.Intent
import android.net.Uri
import dev.kento.core.text.tr
import dev.kento.data.media.MAX_ATTACHMENTS
import dev.kento.data.net.ProviderIssue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/** Text and streams from a system share. No path resolution, implicit file reads, or automatic message send. */
internal data class SharedFiles(val text: String, val uris: List<Uri>)

@Suppress("DEPRECATION")
internal fun readShare(intent: Intent): SharedFiles? {
    if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return null
    val text = linkedSetOf<String>()
    val streams = linkedSetOf<Uri>()
    if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
        intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { streams.addAll(it) }
        intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.forEach { text += it.toString() }
    } else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let(streams::add)
    intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let { text += it.toString() }
    intent.clipData?.let { clip ->
        if (clip.itemCount > MAX_ATTACHMENTS + 1) throw ProviderIssue(tr("Можно прикрепить до 20 файлов к сообщению"))
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            item.uri?.let(streams::add)
            item.text?.let { text += it.toString() }
        }
    }
    if (streams.size > MAX_ATTACHMENTS) throw ProviderIssue(tr("Можно прикрепить до 20 файлов к сообщению"))
    val words = text.filter(String::isNotBlank).joinToString("\n")
    if (words.length > 200_000) throw ProviderIssue(tr("Слишком длинный текст. Прикрепите его файлом"))
    return SharedFiles(words, streams.toList())
}

/** MainActivity invokes this only once the user has passed both device and Kento locks. */
suspend fun importShared(vm: ChatViewModel, intent: Intent): Boolean {
    try {
        val shared = readShare(intent) ?: return false
        if (shared.uris.any { !vm.media.validShareUri(it) } || shared.uris.isEmpty() && shared.text.isBlank())
            throw ProviderIssue(tr("Не удалось прочитать файл. Проверьте формат и доступ."))
        combine(vm.ready, vm.sending, vm.importing) { ready, sending, importing ->
            ready && !sending && !importing
        }.first { it }
        vm.newChat()
        val chat = vm.activeId.value
        vm.input.value = shared.text
        if (shared.uris.isNotEmpty()) vm.changeMedia { vm.media.import(chat, shared.uris) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        vm.problem.value = (e as? ProviderIssue)?.message ?: tr("Не удалось прочитать файл. Проверьте формат и доступ.")
    }
    return true
}

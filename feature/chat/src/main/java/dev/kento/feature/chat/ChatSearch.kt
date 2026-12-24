package dev.kento.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.db.Message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** An uninterrupted text selection, including across Markdown blocks and research markers. */
@Composable
internal fun SelectReplyText(answer: String, close: () -> Unit) {
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Night).systemBarsPadding()) {
            ScreenBar(tr("Выделить текст"), close) { CopyAction(answer, tr("Скопировать ответ")) }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(18.dp)) {
                SelectionContainer { Text(answer, style = ReadingStyle, color = Paper) }
            }
        }
    }
}

private val chatWord = Regex("[\\p{L}\\p{N}]{2,}")
private val markdownMarks = Regex("[|*#`>~]+|\\$\\$|-{3,}")
private val chatSpaces = Regex("\\s+")

/** Words of a chat list query, safe inside an FTS prefix match: letters and digits only, in lower case. */
internal fun chatTerms(query: String): List<String> =
    chatWord.findAll(query.lowercase()).map { it.value.take(40) }.distinct().take(6).toList()

/** One line around the first of [terms]; Markdown marks (table pipes, emphasis, headings, code ticks) only clutter it. */
internal fun chatExcerpt(text: String, terms: List<String>): String {
    val flat = text.replace(markdownMarks, " ").replace(chatSpaces, " ").trim()
    // Searched in the text itself: its lower-case copy can be longer ("İ" becomes two characters) and shift the match.
    val at = terms.mapNotNull { term -> flat.indexOf(term, ignoreCase = true).takeIf { it >= 0 } }.minOrNull() ?: 0
    val start = (at - 30).coerceAtLeast(0).let { s -> flat.lastIndexOf(' ', s).takeIf { it in 0 until at } ?: s }
    val cut = flat.substring(start).take(110).trim()
    return (if (start > 0) "…" else "") + cut + if (start + 110 < flat.length) "…" else ""
}

internal data class ChatHit(val id: Long, val index: Int, val role: String, val excerpt: String)

internal fun matchesInPath(rows: List<Message>, query: String): List<ChatHit> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    return rows.mapIndexedNotNull { i, m ->
        val at = m.text.indexOf(needle, ignoreCase = true)
        if (at < 0) return@mapIndexedNotNull null
        val start = (at - 35).coerceAtLeast(0)
        val end = minOf(m.text.length, at + needle.length + 85)
        val excerpt = (if (start > 0) "…" else "") +
            m.text.substring(start, end).replace('\n', ' ') + if (end < m.text.length) "…" else ""
        ChatHit(m.id, i, m.role, excerpt)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatSearch(vm: ChatViewModel, chat: String, close: () -> Unit) {
    var query by rememberSaveable(chat) { mutableStateOf("") }
    var all by remember(chat) { mutableStateOf<List<Message>?>(null) }
    var failed by remember(chat) { mutableStateOf(false) }
    LaunchedEffect(vm, chat) {
        try { all = vm.searchableMessages(chat) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val matches by produceState(emptyList<ChatHit>(), all, query) {
        value = emptyList()
        if (query.isBlank()) return@produceState
        delay(140)
        value = withContext(Dispatchers.Default) { matchesInPath(all.orEmpty(), query) }
    }
    ModalBottomSheet(close, containerColor = sheetColor, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).imePadding()) {
            SearchField(query, { query = it }, tr("Найти в чате"), Modifier.padding(vertical = 8.dp).fillMaxWidth())
            when {
                failed -> Hint(tr("Не удалось прочитать переписку"))
                all == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                query.isBlank() -> Hint(tr("Поиск по сообщениям текущей ветки"))
                matches.isEmpty() -> Hint(tr("Совпадений нет"))
                else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 430.dp)) {
                    items(matches, key = { it.id }) { hit ->
                        NavigationRow(hit.excerpt, subtitle = if (hit.role == "user") tr("Пользователь") else "Kento") {
                            if (vm.activeId.value == chat) vm.jumpTo(hit)
                            close()
                        }
                        ChoiceDivider()
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

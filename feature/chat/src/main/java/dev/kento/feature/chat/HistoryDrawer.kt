package dev.kento.feature.chat

import dev.kento.core.text.tr

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kento.core.ui.*
import dev.kento.data.db.Conversation

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HistoryDrawer(history: List<Conversation>, active: String, canSwitch: Boolean, vm: ChatViewModel,
    home: () -> Unit, select: (String) -> Unit, newChat: () -> Unit, settings: () -> Unit, dossier: () -> Unit,
    showAll: () -> Unit, search: () -> Unit, pin: (String, Boolean) -> Unit, delete: (String) -> Unit = {},
    openFiles: (() -> Unit)? = null) {
    var menuFor by remember { mutableStateOf<String?>(null) }
    var organize by remember { mutableStateOf<Conversation?>(null) }
    organize?.let { OrganizeDialog(vm, it) { organize = null } }
    val feedback = LocalHapticFeedback.current
    val pinned = remember(history) { history.filter { it.pinned } }
    val recent = remember(history) { history.filterNot { it.pinned } }
    Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(
        Color(0xDB303030), Color(0xB3202020), Color(0x98181818)))).systemBarsPadding()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 15.dp, end = 15.dp, top = 56.dp, bottom = 96.dp)) {
            item {
                Place(Glyph.Home, tr("Главная"), home)
                Place(Glyph.Book, tr("Досье"), dossier)
                AssistantActions(vm)
                if (openFiles != null) Place(Glyph.File, tr("Файлы"), openFiles)
                Place(Glyph.Chat, tr("Показать все"), showAll)
                Spacer(Modifier.height(10.dp))
            }
            if (history.isEmpty()) item { Text(tr("Пока нет переписок"), Modifier.padding(12.dp), color = Muted, fontSize = 15.sp) }
            for (group in listOf(pinned, recent)) {
                if (group.isEmpty()) continue
                item {
                    Text(if (group === pinned) tr("Закреплённые") else tr("Недавние"),
                        Modifier.padding(start = 12.dp, top = 16.dp, bottom = 12.dp),
                        color = Paper, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
                items(group, key = { it.id }) { chat ->
                    Box {
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                            .background(if (chat.id == active) Color.White.copy(alpha = .1f) else Color.Transparent)
                            .combinedClickable(enabled = canSwitch, onLongClick = {
                                feedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                menuFor = chat.id
                            }) { select(chat.id) }.heightIn(min = 46.dp).padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(chat.title, color = Paper, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        DropdownMenu(menuFor == chat.id, { menuFor = null }, containerColor = menuColor) {
                            OrganizeActions(vm, chat, { menuFor = null }, { organize = chat })
                            DropdownMenuItem(text = { Text(if (chat.pinned) tr("Открепить") else tr("Закрепить")) },
                                onClick = { menuFor = null; pin(chat.id, !chat.pinned) },
                                leadingIcon = { Symbol(Glyph.Pin, color = Paper, size = 18.dp) })
                            DropdownMenuItem(text = { Text(tr("Удалить чат")) }, onClick = { menuFor = null; delete(chat.id) },
                                leadingIcon = { Symbol(Glyph.Trash, color = Paper, size = 18.dp) })
                        }
                    }
                }
            }
        }
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xED202020), Color(0xFF202020))))
            .padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.height(48.dp).clip(CircleShape).background(ActionBlue)
                .combinedClickable(enabled = canSwitch, role = Role.Button, onClick = newChat,
                    onLongClickLabel = tr("Новый временный чат"), onLongClick = { vm.newTemporary(); home() })
                .padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Symbol(Glyph.New, size = 22.dp)
                Text(tr("Новый чат"), color = Paper, fontSize = 16.sp)
            }
            Spacer(Modifier.weight(1f))
            Row(Modifier.height(48.dp).surface(CircleShape, SurfaceHigh, outline = true),
                verticalAlignment = Alignment.CenterVertically) {
                ToolButton(Glyph.Search, tr("Поиск по чатам"), search)
                Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = settings)
                    .semantics(mergeDescendants = true) { contentDescription = tr("Настройки") },
                    contentAlignment = Alignment.Center) {
                    Box(Modifier.size(32.dp).background(Color(0xFFCD5000), CircleShape), contentAlignment = Alignment.Center) {
                        Symbol(Glyph.Settings, size = 20.dp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun Place(icon: Glyph, title: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = open).heightIn(min = 58.dp)
        .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(15.dp)) {
        Symbol(icon, color = Paper, size = 26.dp)
        Text(title, color = Paper, fontSize = 23.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-.45).sp)
    }
}

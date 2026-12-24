package dev.kento.feature.chat

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.tools.Decision
import dev.kento.data.tools.ToolLogEntry
import dev.kento.data.tools.ToolQuestions
import dev.kento.data.web.ResearchPlan
import dev.kento.data.web.Trail
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.math.BigDecimal
import java.math.MathContext

@Composable
internal fun ToolApprovalCard(chatId: String) {
    val pending by ToolQuestions.pending.collectAsStateWithLifecycle()
    val question = pending.firstOrNull { it.chatId == chatId } ?: return
    key(question) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
            .heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
            ChoiceGroup(Card) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(if (question.writes) tr("Подтвердите действие") else tr("Разрешить вызов?"), color = Paper, fontSize = 17.sp)
                    Text(question.destination ?: question.name, color = Accent, fontSize = 15.sp)
                    if (question.forced) Text(tr("Для этого действия требуется отдельное подтверждение."), color = Muted, fontSize = 14.sp)
                    SelectionContainer { Text(question.arguments, color = Paper, fontSize = 14.sp) }
                }
                ChoiceDivider()
                NavigationRow(tr("Разрешить один раз"), trailing = null, tint = Accent) { question.resolve(Decision.Once) }
                if (!question.forced) {
                    ChoiceDivider()
                    NavigationRow(tr("Всегда для этого инструмента"), trailing = null) { question.resolve(Decision.Always) }
                }
                ChoiceDivider()
                NavigationRow(tr("Отклонить"), trailing = null, tint = Warning) { question.resolve(Decision.Reject) }
            }
        }
    }
}

@Composable
internal fun ToolLogSection(raw: String) {
    val log = remember(raw) { ToolLogEntry.decode(raw) }
    if (log.isEmpty()) return
    SectionLabel(tr("Вызовы инструментов"))
    log.forEach { call ->
        val status = when (call.status) {
            "done" -> tr("Готово")
            "denied" -> tr("Отклонено")
            "cancelled" -> tr("Отменено")
            else -> tr("Ошибка")
        }
        Text(tr("{0} · {1} · {2} мс", call.name, status, call.durationMs), color = Muted, fontSize = 14.sp)
    }
}

/** Intercept Compose LinkAnnotation.Url without caching an Activity or a per-reply handler in the Markdown cache. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SourceLinks(trail: Trail?, content: @Composable () -> Unit) {
    var target by remember { mutableStateOf<String?>(null) }
    val handler = remember {
        object : UriHandler {
            override fun openUri(uri: String) {
                val url = uri.toHttpUrlOrNull() ?: return
                if (url.username.isBlank() && url.password.isBlank()) target = url.toString()
            }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides handler, content = content)
    val address = target ?: return
    val visit = remember(address, trail) { trail?.source(address) }
    val context = LocalContext.current
    var failed by remember(address) { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = { target = null }, containerColor = sheetColor) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
            .padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(visit?.title?.takeIf(String::isNotBlank) ?: address.toHttpUrlOrNull()?.host.orEmpty(),
                color = Paper, fontSize = 20.sp)
            Text(address, color = Muted, fontSize = 14.sp)
            if (visit == null) Notice(tr("Не из найденных источников"), pulse = false)
            else {
                val status = if (visit.read) tr("Страница прочитана") else tr("Из поисковой выдачи")
                Hint(listOfNotNull(status, visit.published).joinToString(" · "))
                if (visit.excerpt.isNotBlank()) SelectionContainer { Text(visit.excerpt, color = Paper, fontSize = 15.sp) }
            }
            if (failed) Notice(tr("Не удалось открыть ссылку"))
            CardAction(tr("Открыть в браузере"), {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, address.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                    target = null
                } catch (_: RuntimeException) { failed = true }
            })
        }
    }
}

private fun priceText(price: Double) = "$" + BigDecimal.valueOf(price).round(MathContext(3)).stripTrailingZeros().toPlainString()

@Composable
internal fun ResearchBadge(vm: ChatViewModel) {
    val plan by vm.deepPlan.collectAsStateWithLifecycle()
    val selected = plan ?: return
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("Исследование · до {0} поисков · {1}", selected.rounds, priceText(selected.budgetUsd)),
            color = Accent, fontSize = 14.sp, modifier = Modifier.weight(1f))
        ToolButton(Glyph.Close, tr("Выключить исследование"), { vm.deepPlan.value = null })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ResearchSheet(vm: ChatViewModel, dismiss: () -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var rounds by remember { mutableIntStateOf(vm.deepPlan.value?.rounds ?: 3) }
    var amount by remember { mutableStateOf(vm.deepPlan.value?.budgetUsd?.toString() ?: "0.10") }
    val budget = amount.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    val plan = budget?.let { ResearchPlan(rounds, it) }
    val estimate = settings?.let { plan?.estimate(it) }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = sheetColor,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
            .padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr("Углублённое исследование"), color = Paper, fontSize = 20.sp)
            Hint(tr("Для нового текстового вопроса. Модель составит план, сопоставит прочитанные страницы и проверит расхождения."))
            SectionLabel(tr("Максимум поисков"))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                for (n in 1..5) FilterChip(selected = rounds == n, onClick = { rounds = n }, label = { Text(n.toString()) })
            }
            FieldCard(tr("Бюджет исследования, USD"), amount, { amount = it.take(14) })
            when {
                budget == null -> Notice(tr("Введите положительную сумму"))
                estimate == null -> Notice(tr("Цена модели неизвестна. Сначала укажите её в настройках."))
                estimate > budget -> Notice(tr("Оценка ≈ {0} выше бюджета", priceText(estimate)))
                else -> Hint(tr("По тарифу модели ≈ {0}. Без платных поисковых API. Перед каждым запросом заново проверяем оценку.", priceText(estimate)))
            }
            Hint(tr("Ключевые слова уйдут в DuckDuckGo или выбранный SearXNG, выдержки со страниц — вашей модели. Оценка не гарантирует сумму счёта провайдера."))
            CardAction(tr("Для следующего вопроса"), {
                vm.deepPlan.value = plan
                dismiss()
            }, enabled = plan != null && estimate != null && estimate <= plan.budgetUsd)
        }
    }
}

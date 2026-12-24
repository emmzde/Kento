package dev.kento.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.db.*
import dev.kento.data.net.Usage
import dev.kento.data.settings.*
import kotlinx.coroutines.*
import java.math.BigDecimal
import java.math.RoundingMode

private fun money(amount: Double): String = if (!amount.isFinite()) "?" else
    BigDecimal.valueOf(amount).setScale(7, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

@Composable
internal fun SpendingPage(book: ProfileBook, vm: SettingsEditor) {
    val context = LocalContext.current
    val db = remember(context) { KentoDb.open(context) }
    val rows by remember(db) { db.ledger().observe() }.collectAsStateWithLifecycle(emptyList())
    val chats by remember(db) { db.chats().history() }.collectAsStateWithLifecycle(emptyList())
    val titles = remember(chats) { chats.associate { it.id to it.title } }
    var range by remember { mutableStateOf("month") }
    var group by remember { mutableStateOf("connection") }
    var pageSize by remember(range, group) { mutableIntStateOf(25) }
    val now by produceState(System.currentTimeMillis(), rows) {
        while (isActive) { value = System.currentTimeMillis(); delay(60_000) }
    }
    val result by produceState(SpendingSummary(), rows, book.limits, now, range, group) {
        val snapshot = rows
        val time = now
        val period = range
        val grouping = group
        value = withContext(Dispatchers.Default) { summarizeSpending(snapshot, book.limits, time, period, grouping) }
    }
    SectionLabel(tr("Расходы"))
    ChoiceGroup(Card) {
        DropRow(tr("Период"), range, linkedMapOf("day" to tr("Сегодня"), "month" to tr("Этот месяц"),
            "all" to tr("Всё время"))) { range = it }
        ChoiceDivider()
        UsageRows(tr("Всего"), result.total)
    }
    result.status?.takeIf { it.warn }?.let { Hint(it.reason()) }
    Limits(book.limits, vm)
    SectionLabel(tr("Разбивка"))
    ChoiceGroup(Card) {
        DropRow(tr("Группировать"), group, linkedMapOf("connection" to tr("По подключениям"),
            "model" to tr("По моделям"), "chat" to tr("По чатам"), "kind" to tr("По видам запросов"))) { group = it }
        for ((id, amount) in result.groups.take(pageSize)) {
            val name = when (group) {
                "connection" -> if (id == WEB_CONNECTION) tr("Веб-поиск")
                    else book.profiles.firstOrNull { it.id == id }?.displayName() ?: id.ifBlank { tr("Неизвестно") }
                "chat" -> if (id.isEmpty()) tr("Вне чата") else titles[id]?.ifBlank { null } ?: tr("Чат {0}", id.take(8))
                "kind" -> spendingKind(id) ?: id
                else -> id.ifBlank { tr("Неизвестно") }
            }
            ChoiceDivider()
            UsageRows(name, amount)
        }
    }
    if (result.groups.size > pageSize) TextButton({ pageSize += 25 }) { Text(tr("Показать ещё")) }
    SectionLabel(tr("Баланс"))
    val scope = rememberCoroutineScope()
    val supported = book.profiles.filter { it.configured && (it.provider in
        setOf("refuseless", "deepseek", "openuncensored", "openrouter") || it.compatibility.balancePath.isNotBlank()) }
    if (supported.isEmpty()) Hint(tr("Среди подключений нет провайдеров с доступным балансом."))
    else ChoiceGroup(Card) {
        supported.forEachIndexed { i, account ->
            if (i > 0) ChoiceDivider()
            key(account) {
                var value by remember { mutableStateOf("") }
                var pending by remember { mutableStateOf(false) }
                NavigationRow(account.displayName(), value.ifBlank { tr("Запросить") }, subtitle = host(account.baseUrl),
                    trailing = Glyph.Refresh) {
                    if (!pending) scope.launch {
                        pending = true
                        value = tr("Проверяем…")
                        try {
                            val balance = vm.balance(account)
                            value = balance?.let { money(it.amount) + " " + it.currency } ?: tr("Баланс недоступен")
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { value = tr("Баланс недоступен") }
                        finally { pending = false }
                    }
                }
            }
        }
    }
}

@Composable
private fun UsageRows(name: String, amount: Usage) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(name, color = Paper)
        Text(tr("Списано: {0} USD · оценка: ≈{1} USD", money(amount.charged), money(amount.estimated)), color = Accent)
        Text(tr("Запросов: {0} · вход: {1} · выход: {2}", amount.requests, amount.input, amount.output), color = Muted)
        if (amount.cached + amount.reasoning + amount.cacheWrite > 0)
            Text(tr("Кэш: {0} / {1} · рассуждения: {2}", amount.cached, amount.cacheWrite, amount.reasoning), color = Muted)
        if (amount.unpriced > 0) Text(tr("Без цены: {0}", amount.unpriced), color = Warning)
        if (amount.guessed > 0) Text(tr("Токены оценены для {0} запросов", amount.guessed), color = Muted)
    }
}

@Composable
private fun Limits(limits: SpendingLimits, vm: SettingsEditor) {
    var day by remember { mutableStateOf(limits.dayUsd.takeIf { it > 0 }?.let(::money).orEmpty()) }
    var month by remember { mutableStateOf(limits.monthUsd.takeIf { it > 0 }?.let(::money).orEmpty()) }
    fun update(daily: String, monthly: String) {
        val d = daily.ifBlank { "0" }.toDoubleOrNull() ?: return
        val m = monthly.ifBlank { "0" }.toDoubleOrNull() ?: return
        if (d !in 0.0..1e9 || m !in 0.0..1e9) return
        vm.changeBook { it.copy(limits = it.limits.copy(dayUsd = d, monthUsd = m)) }
    }
    fun valid(text: String) = text.length < 18 && text.count { it == '.' } <= 1 && text.all { it.isDigit() || it == '.' } &&
        (text.toDoubleOrNull() ?: 0.0) in 0.0..1e9
    SectionLabel(tr("Лимиты в USD"))
    val keyboard = KeyboardOptions(keyboardType = KeyboardType.Decimal)
    FieldCard(tr("За день"), day, { input -> input.replace(',', '.').let { if (valid(it)) { day = it; update(it, month) } } },
        placeholder = tr("Без лимита"), keyboard = keyboard)
    FieldCard(tr("За месяц"), month, { input -> input.replace(',', '.').let { if (valid(it)) { month = it; update(day, it) } } },
        placeholder = tr("Без лимита"), keyboard = keyboard)
    ChoiceGroup(Card) {
        SwitchRow(tr("Строгий лимит"), limits.strict, tr("Без разовых исключений и запросов с неизвестной ценой")) { enabled ->
            vm.changeBook { it.copy(limits = it.limits.copy(strict = enabled)) }
        }
    }
    Hint(tr("0 отключает лимит. Предупреждение на 80%, остановка на 100%. Удаление чата не обнуляет расходы. Оценка может отличаться от счёта провайдера."))
}

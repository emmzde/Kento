package dev.kento.feature.settings

import android.content.res.AssetManager
import android.os.Build
import android.net.Uri
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.kento.core.text.I18n
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.ReleaseCheck
import kotlinx.coroutines.*

@Composable
internal fun AboutPage(book: ProfileBook, vm: SettingsEditor) {
    val context = LocalContext.current
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    val scope = rememberCoroutineScope()
    var latest by remember { mutableStateOf(ReleaseCheck.cached(context)) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    SectionLabel("Kento " + version)
    ChoiceGroup(Card) {
        NavigationRow(if (busy) tr("Проверяем…") else tr("Проверить обновления"), icon = Glyph.Refresh,
            subtitle = tr("Запрос к GitHub раскрывает ваш IP-адрес")) {
            if (!busy) scope.launch {
                busy = true
                try { latest = ReleaseCheck.fetch(context); error = false }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { error = true }
                finally { busy = false }
            }
        }
        ChoiceDivider()
        SwitchRow(tr("Проверять раз в неделю"), book.weeklyUpdates,
            tr("Без автоматической установки. Результат появится здесь.")) { enabled ->
            vm.changeBook { it.copy(weeklyUpdates = enabled) }
        }
        ChoiceDivider()
        NavigationRow("GitHub", "emmzde/Kento", Glyph.Github) { context.openKentoLink(ReleaseCheck.HOME) }
    }
    if (error) Hint(tr("Не удалось получить сведения о последнем выпуске"))
    latest?.let { release ->
        val newer = release.newerThan(version)
        SectionLabel(if (newer) tr("Доступно обновление: {0}", release.tag) else tr("Обновлений нет"))
        if (release.notes.isNotBlank()) Fold(tr("Что нового"), release.tag) {
            SelectionContainer { Text(release.notes, color = Muted) }
        }
        if (newer) {
            val apk = release.apk
            CardAction(if (apk == null) tr("Перейти к выпуску") else tr("Скачать APK"), {
                context.openKentoLink(apk ?: release.page)
            })
        }
    }
    SectionLabel(tr("Лицензии"))
    var licenses by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) { licenses = withContext(Dispatchers.IO) { context.assets.licenseFiles("licenses") } }
    for (name in licenses) Fold(name.substringAfterLast('/').substringBefore(".txt")) {
        val content by produceState("", name) {
            value = withContext(Dispatchers.IO) {
                runCatching { context.assets.open(name).bufferedReader().use { it.readText() } }.getOrDefault("")
            }
        }
        SelectionContainer { Text(content, color = Muted) }
    }
}

private fun AssetManager.licenseFiles(path: String): List<String> {
    val children = list(path).orEmpty()
    return if (children.isEmpty()) listOfNotNull(path.takeIf { it.endsWith(".txt") })
        else children.sorted().flatMap { licenseFiles("$path/$it") }
}

@Composable
internal fun ReportIssue() {
    val context = LocalContext.current
    CardAction(tr("Сообщить об ошибке"), {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        val language = if (I18n.english) "en" else "ru"
        val title = Uri.encode("Kento " + version + " · Android " + Build.VERSION.RELEASE + ": ")
        context.openKentoLink(ReleaseCheck.HOME + "/issues/new?template=bug_" + language + ".md&title=" + title)
    })
    Hint(tr("Откроется форма GitHub с версией Kento и Android. Журнал не прикладывается автоматически."))
}

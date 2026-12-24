package dev.kento.feature.settings

import android.app.KeyguardManager
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.settings.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

interface PrivacyController {
    /** Production delegates final removal of all package-private data to Android, which kills the process. */
    suspend fun eraseKento()
}

@Composable
internal fun PrivacyPage(book: ProfileBook, vm: SettingsEditor) {
    val context = LocalContext.current
    val privacy = book.privacy
    val scope = rememberCoroutineScope()
    var secureRequired by remember { mutableStateOf(false) }
    var stage by remember { mutableIntStateOf(0) }
    var wiping by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    SectionLabel(tr("Доступ"))
    ChoiceGroup(Card) {
        SwitchRow(tr("Блокировка приложения"), privacy.lock,
            tr("Сильная биометрия или пароль устройства. На Android 8–10 используется пароль устройства.")) { enabled ->
            secureRequired = enabled && !context.getSystemService(KeyguardManager::class.java).isDeviceSecure
            if (!secureRequired) vm.changeBook { it.copy(privacy = it.privacy.copy(lock = enabled)) }
        }
        if (privacy.lock) {
            ChoiceDivider()
            DropRow(tr("После сворачивания"), privacy.lockMinutes.toString(), linkedMapOf(
                "0" to tr("Сразу"), "1" to tr("Через минуту"), "5" to tr("Через 5 минут"),
                "15" to tr("Через 15 минут"), "30" to tr("Через 30 минут"))) { value ->
                vm.changeBook { it.copy(privacy = it.privacy.copy(lockMinutes = value.toInt())) }
            }
        }
        ChoiceDivider()
        SwitchRow(tr("Запретить снимки экрана"), privacy.secure, tr("Скрывает экран при записи и в списке недавних приложений")) { enabled ->
            vm.changeBook { it.copy(privacy = it.privacy.copy(secure = enabled)) }
        }
    }
    if (secureRequired) Hint(tr("Сначала задайте пароль или PIN-код в настройках Android."))
    SectionLabel(tr("Какие данные куда уходят"))
    for (s in book.profiles) {
        val roles = book.roles.filterValues { it.connectionId == s.id }.keys.toMutableSet()
        if (s.id == book.activeId) roles += "chat"
        if (s.id == book.backgroundSettings().id && book.memory.background) roles += "background"
        if (s.id == book.speech.connectionId) roles += "speech"
        if (s.id == book.images.connectionId) roles += "image"
        val reserve = book.profiles.any { p -> p.reserve.values.flatten().any { it.connectionId == s.id } }
        Fold(s.displayName(), host(s.baseUrl)) {
            if (s.needsReview) Hint(tr("Сначала подтвердите адрес подключения"))
            Hint(tr("Проверка подключения передаёт этому серверу ключ для каталога и доступного баланса."))
            if ("chat" in roles || reserve || book.assistants.any { it.connectionId == s.id }) {
                Hint(tr("Чат: сообщения, инструкции и выбранные вложения. При использовании соответствующих функций также передаются результаты поиска, инструментов и факты из памяти."))
            }
            if (reserve) Hint(tr("Резерв: тот же контекст может уйти этому серверу, если основной не начал ответ."))
            if ("background" in roles) Hint(tr("Фон: текст беседы для заголовка, сводки и, если включена память, извлечения фактов."))
            if ("image" in roles || "edit" in roles) Hint(tr("Изображения: описание и выбранные фотографии для создания или правки."))
            if ("speech" in roles) Hint(tr("Диктовка: запись голоса, только после запуска записи."))
            if ("tts" in roles) Hint(tr("Озвучка: текст выбранного ответа."))
            if ("voice" in roles) Hint(tr("Голосовой режим: речь и контекст разговора во время сеанса."))
            s.proxy?.let { proxy -> Hint(tr("Прокси: {0}. Он видит адрес назначения; незашифрованный HTTP раскрывает и содержание.", proxy.host)) }
        }
    }
    if (book.images.configured && book.images.connectionId.isEmpty()) Hint(host(book.images.baseUrl) + " · " +
        tr("Изображения: описание и выбранные фотографии для создания или правки."))
    if (book.speech.configured && book.speech.connectionId.isEmpty()) Hint(host(book.speech.baseUrl) + " · " +
        tr("Диктовка: запись голоса, только после запуска записи."))
    val engine = if (book.web.engine == "SearXNG") host(book.web.instance) else tr(book.web.engine)
    Hint(tr("Поиск: {0}. Поисковик получает запрос, а не всю переписку. Страницы загружаются напрямую с сайтов, им виден IP-адрес.", engine))
    book.tools.servers.filter { it.enabled }.forEach {
        Hint(tr("MCP · {0}: аргументы разрешённых вызовов и данные авторизации сервера.", host(it.url)))
    }
    if (book.weeklyUpdates) Hint(tr("Раз в неделю GitHub видит запрос проверки обновлений и ваш IP-адрес."))
    Hint(tr("На телефоне остаются история, досье, журналы, статистика и ключи в защищённых настройках. Отправленные данные обрабатываются по правилам выбранных сервисов."))
    SectionLabel(tr("Данные приложения"))
    TextButton({ stage = 1 }, enabled = !wiping) { Text(tr("Удалить все данные"), color = Warning) }
    if (stage > 0) EditPanel(if (stage == 1) tr("Удалить все данные?") else tr("Подтвердить окончательное удаление?"),
        { if (!wiping) stage = 0 }, {
            if (stage == 1) stage = 2
            else if (!wiping) {
                wiping = true
                scope.launch {
                    try {
                        check(vm.flush())
                        (context.applicationContext as PrivacyController).eraseKento()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true; stage = 0; wiping = false }
                }
            }
        }, enabled = !wiping, action = if (stage == 1) tr("Продолжить") else tr("Удалить навсегда")) {
        Text(if (stage == 1) tr("С этого устройства исчезнут все чаты, вложения, настройки, ключи, досье, журналы и загруженные модели.")
            else tr("Это необратимо. Kento закроется и при следующем запуске покажет приветствие. Копии, сохранённые вне приложения, и данные у провайдеров не удаляются."))
    }
    if (failed) Hint(tr("Не удалось очистить всё. Откройте настройки Android и очистите хранилище Kento."))
}

package dev.kento.feature.settings

import dev.kento.core.text.tr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.ui.*
import dev.kento.data.settings.ImageEndpoint
import dev.kento.data.net.ImageModel
import dev.kento.data.net.imageQuote
import dev.kento.data.settings.displayName
import dev.kento.data.net.friendlyError
import kotlinx.coroutines.CancellationException

/** Native picture catalogues are separate from text models, including on the same account. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ImagesPage(endpoint: ImageEndpoint, vm: SettingsEditor) {
    val checking by vm.checkingImages.collectAsStateWithLifecycle()
    val book by vm.book.collectAsStateWithLifecycle()
    val profiles = book ?: return
    val sources = profiles.profiles.filter { it.provider in setOf("openuncensored", "openrouter", "gemini", "openai") && it.configured }
    var role by remember { mutableStateOf<String?>(null) }
    var connection by remember { mutableStateOf<String?>(null) }
    Spacer(Modifier.height(4.dp))
    if (sources.isNotEmpty()) {
        ChoiceGroup(Card) {
            for (name in listOf("image", "edit")) {
                if (name == "edit") ChoiceDivider()
                val selected = profiles.forRole(name)
                NavigationRow(if (name == "image") tr("Модель для генерации") else tr("Модель для редактирования"),
                    subtitle = selected?.let { it.displayName() + " · " + it.model } ?: tr("Выбрать подключение")) {
                    role = name; connection = null
                }
            }
        }
        Hint(tr("В каталоге показаны модели выбранного подключения. Если цены нет, проверьте тариф у провайдера."))
    } else Hint(tr("Добавьте OpenAI, Gemini, OpenRouter или OpenUncensored в «Подключениях»."))
    role?.let { target ->
        val account = sources.find { it.id == connection }
        val edit = target == "edit"
        ModalBottomSheet(onDismissRequest = { role = null }, containerColor = sheetColor) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                if (account == null) {
                    SectionLabel(tr("Выбрать подключение"))
                    LazyColumn(Modifier.heightIn(max = 430.dp)) {
                        items(sources, key = { it.id }) { source ->
                            NavigationRow(source.displayName(), subtitle = source.baseUrl) { connection = source.id }
                        }
                    }
                } else {
                    var models by remember(account) { mutableStateOf<List<ImageModel>?>(null) }
                    var problem by remember(account) { mutableStateOf<String?>(null) }
                    var query by remember(account) { mutableStateOf("") }
                    val targetEndpoint = remember(account) { ImageEndpoint(apiKey = account.apiKey, provider = account.provider,
                        baseUrl = account.baseUrl, connectionId = account.id, proxy = account.proxy) }
                    LaunchedEffect(account) {
                        try {
                            models = vm.imageModels(targetEndpoint)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { problem = friendlyError(e) }
                    }
                    val choices = models.orEmpty().filter { (if (edit) it.edit else it.generate) &&
                        (it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)) }
                    SectionLabel(account.displayName())
                    SearchField(query, { query = it }, tr("Поиск модели"), Modifier.fillMaxWidth().padding(vertical = 6.dp))
                    if (choices.isEmpty()) Hint(problem ?: if (models == null) tr("Проверяем…") else tr("Совпадений нет"))
                    LazyColumn(Modifier.heightIn(max = 430.dp).imePadding()) {
                        items(choices, key = { it.id }) { model ->
                            NavigationRow(model.name, subtitle = listOfNotNull(model.id.takeIf { it != model.name },
                                targetEndpoint.imageQuote(model, if (edit) 1 else 0)).joinToString(" · ")) {
                                val catalog = models.orEmpty()
                                vm.changeBook { current ->
                                    val linked = current.withRole(target, account.id, model.id)
                                    if (linked.images.connectionId == account.id && linked.images.apiKey == account.apiKey &&
                                        linked.images.baseUrl == account.baseUrl)
                                        linked.copy(images = linked.images.copy(catalog = catalog)) else linked
                                }
                                role = null
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
        }
    }
    if (endpoint.connectionId.isNotBlank()) {
        CardAction(if (checking) tr("Проверяем…") else tr("Проверить и загрузить модели"), vm::checkImages,
            enabled = !checking && endpoint.configured)
        return
    }
    SectionLabel("OpenUncensored")
    SecretField(tr("API-ключ"), endpoint.apiKey, { v -> vm.editImages { it.copy(apiKey = v) } })
    CardAction(if (checking) tr("Проверяем…") else tr("Проверить и загрузить модели"), vm::checkImages,
        enabled = !checking && endpoint.configured)
    if (endpoint.catalog.isNotEmpty()) {
        val edits = endpoint.catalog.count { it.edit }
        Hint(tr("Моделей: {0}, из них с редактированием по фото: {1}. ", endpoint.catalog.size, edits) +
            endpoint.catalog.take(6).joinToString(", ") { it.name } + if (endpoint.catalog.size > 6) "…" else "")
    }
    Hint(tr("Картинки создаются и редактируются через api.openuncensored.com, оплата за каждое изображение по цене каталога. ") +
        tr("Ключ начинается с ou- и хранится зашифрованным."))
    if (endpoint.configured) CardAction(tr("Удалить ключ"), { vm.editImages { ImageEndpoint() } })
}

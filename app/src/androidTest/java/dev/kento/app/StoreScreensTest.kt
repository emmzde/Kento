package dev.kento.app

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.core.text.I18n
import dev.kento.core.text.tr
import dev.kento.data.db.UsageEntry
import dev.kento.data.db.WEB_CONNECTION
import dev.kento.data.net.Usage
import dev.kento.data.settings.*
import dev.kento.data.web.Trail
import dev.kento.data.web.Visit
import dev.kento.feature.chat.ChatViewModel
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*

/** Run in a separate process for each locale, on an empty QA emulator. No real messages, keys or network. */
class StoreScreensTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()

    /** A plausible month of small amounts; the numbers belong to nobody. */
    private fun spending(connection: String, chat: String): List<UsageEntry> = listOf(
        Triple("chat", 42, 0.1184), Triple("tool", 17, 0.0461), Triple("search", 9, 0.0),
        Triple("title", 12, 0.0007), Triple("facts", 12, 0.0032), Triple("image", 3, 0.12)
    ).map { (kind, requests, cost) ->
        val exact = kind == "image"
        UsageEntry(connectionId = if (kind == "search") WEB_CONNECTION else connection, modelId = "Kento Chat", chatId = chat, kind = kind,
            priceSource = "catalog", usage = Usage(input = requests * 2_150L, output = requests * 310L, requests = requests,
                charged = if (exact) cost else 0.0, estimated = if (exact) 0.0 else cost, exact = if (exact) requests else 0,
                unpriced = if (kind == "search") requests else 0).encode())
    }

    @Test fun localizedScreensFromSyntheticConversation() {
        val language = InstrumentationRegistry.getArguments().getString("storeLocale")
        Assume.assumeTrue(language == "ru" || language == "en")
        check(app.packageName == "dev.kento.app.qa")
        val current = runBlocking { app.settings.profiles.first() }
        check(current.secrets().isEmpty() && runBlocking { app.db.latest() } == null)
        val id = UUID.randomUUID().toString()
        val sky = UUID.randomUUID().toString()
        val english = language == "en"
        val account = Settings(id = "demo", name = "Kento", model = "Kento Chat", catalogLoaded = true,
            catalogVersion = CATALOG_VERSION, catalogAt = System.currentTimeMillis(),
            catalog = listOf(ModelOption("Kento Chat", vision = true, tools = true)))
        val user = if (english) "I have an afternoon in Baku. What can I see on foot?"
            else "У меня полдня в Баку. Что посмотреть пешком?"
        val answer = if (english) "Start inside the **Old City**. The shaded lanes around the Palace of the Shirvanshahs are worth a slow walk.\n\n### A route to the water\n\n1. Walk downhill to the Maiden Tower.\n2. Cross to the seaside boulevard.\n3. Follow the promenade toward the Carpet Museum.\n\nSave the last hour for tea by the Caspian."
            else "Начни со **Старого города**. Оставь время на тенистые улочки вокруг Дворца ширваншахов.\n\n### Маршрут к морю\n\n1. Спустись к Девичьей башне.\n2. Перейди на Приморский бульвар.\n3. Иди вдоль набережной к Музею ковра.\n\nПоследний час оставь на чай у Каспия."
        fun shot(name: String) {
            ui.waitForIdle()
            Thread.sleep(850)
            val screen = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            val dir = File(app.getExternalFilesDir(null), "shots/store-" + language).apply { mkdirs() }
            File(dir, name + ".png").outputStream().use { check(screen.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            screen.recycle()
        }
        try {
            I18n.force(if (english) I18n.EN else I18n.RU)
            runBlocking {
                app.settings.updateBook { ProfileBook(profiles = listOf(account), activeId = account.id) }
                val first = app.db.start(id, user, account.model, connectionId = account.id)
                app.db.checkpoint(first, answer, "", "done")
            }
            ui.activityRule.scenario.recreate()
            val chat = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
            ui.waitUntil(20_000) { chat.ready.value }
            ui.runOnIdle { chat.select(id) }
            ui.waitUntil(20_000) { chat.page.value.id == id && ui.onAllNodesWithText(user).fetchSemanticsNodes().isNotEmpty() }
            shot("01-chat")
            ui.onNodeWithContentDescription(tr("Прикрепить")).performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(tr("Фото")).fetchSemanticsNodes().isNotEmpty() }
            // Expand the real sheet to keep its lower actions above three-button navigation.
            ui.onNode(isRoot() and hasAnyDescendant(hasText(tr("Фото"))))
                .performTouchInput { swipeUp(startY = height * .78f, endY = height * .25f) }
            ui.onNodeWithText(tr("Модель и рассуждения")).assertIsDisplayed()
            shot("02-attachments")
            val original = chat.search.value
            ui.onNodeWithText(tr("Веб-поиск")).performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText(tr("Фото")).fetchSemanticsNodes().isEmpty() }
            ui.runOnIdle { if (chat.search.value != original) chat.toggleSearch() }
            ui.onNodeWithContentDescription(tr("История чатов")).performClick()
            ui.onNodeWithContentDescription(tr("Настройки")).performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(tr("Поиск в настройках")).fetchSemanticsNodes().isNotEmpty() }
            shot("03-settings")
            ui.onNodeWithContentDescription(tr("Подключение")).performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(tr("Добавить подключение")).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(tr("Добавить подключение")).performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(tr("Найти провайдера")).fetchSemanticsNodes().isNotEmpty() }
            shot("04-providers")
            ui.onNodeWithText(tr("Отмена")).performClick()
            ui.onNodeWithContentDescription(tr("Назад")).performClick()

            runBlocking { app.database.ledger().addAll(spending(account.id, id)) }
            ui.onNodeWithText(tr("Расходы и лимиты")).performScrollTo().performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(tr("Группировать")).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(tr("Группировать")).performClick()
            ui.onNodeWithText(tr("По видам запросов")).performClick()
            shot("05-spending")
            ui.onNodeWithContentDescription(tr("Назад")).performClick()
            ui.onNodeWithContentDescription(tr("Назад")).performClick()
            if (ui.onAllNodesWithText(tr("Главная")).fetchSemanticsNodes().isNotEmpty()) ui.onNodeWithText(tr("Главная")).performClick()

            val question = if (english) "When is the best night to see the Leonids?" else "В какую ночь лучше смотреть Леониды?"
            runBlocking {
                val reply = app.db.start(sky, question, account.model, connectionId = account.id)
                app.db.checkpoint(reply, if (english) "Plan for the night of **17 to 18 November**, after midnight. Leo is high by then and the shower is close to its peak.\n\n- Leave the city lights and give your eyes 20 minutes.\n- Look at the darkest part of the sky, not at Leo itself.\n- Check the Moon: a bright one hides the faint meteors.\n\n[NASA](https://science.nasa.gov/solar-system/meteors-meteorites/leonids/) lists the shower among the fastest of the year, about 71 km per second."
                    else "Ночь с **17 на 18 ноября**, после полуночи. К этому времени Лев стоит высоко, а поток близок к максимуму.\n\n- Уезжайте от городских огней и дайте глазам 20 минут.\n- Смотрите в самую тёмную часть неба, а не на сам Лев.\n- Проверьте Луну: яркая скрывает слабые метеоры.\n\n[NASA](https://science.nasa.gov/solar-system/meteors-meteorites/leonids/) относит поток к самым быстрым за год: около 71 км в секунду.", "", "done")
                app.db.setResearch(reply, Trail(listOf(if (english) "Leonids peak night" else "Леониды максимум потока"), listOf(
                    Visit("https://science.nasa.gov/solar-system/meteors-meteorites/leonids/", "Leonids", read = true),
                    Visit("https://en.wikipedia.org/wiki/Leonids", "Leonids", read = true),
                    Visit("https://www.imo.net/", "International Meteor Organization")), at = 0, seconds = 4).encode())
                app.db.archive(id, false)
            }
            ui.runOnIdle { chat.select(sky) }
            ui.waitUntil(20_000) { ui.onAllNodesWithText(question).fetchSemanticsNodes().isNotEmpty() }
            Thread.sleep(6_000) // the icons of the sites
            shot("06-search")

            runBlocking {
                val first = app.db.recent(id, 2).first().first { it.role == "assistant" }
                val next = checkNotNull(app.db.retryBranch(id, first.id, account.model, account.id))
                app.db.checkpoint(next, if (english) "Take the funicular up to **Highland Park** first and see the whole bay at once. Then walk down.\n\n1. Steps from the park to the old walls.\n2. The Maiden Tower and the lanes behind it.\n3. Tea on the boulevard as the lights come on."
                    else "Сначала поднимись на фуникулёре в **Нагорный парк**: оттуда видна вся бухта. Потом иди вниз.\n\n1. По ступеням от парка к старым стенам.\n2. Девичья башня и улочки за ней.\n3. Чай на бульваре, когда зажгутся огни.", "", "done")
            }
            ui.runOnIdle { chat.select(id) }
            ui.waitUntil(20_000) { ui.onAllNodesWithContentDescription(tr("Предыдущая ветка")).fetchSemanticsNodes().isNotEmpty() }
            shot("07-branches")
        } finally {
            runBlocking { app.db.deleteAll(listOf(id, sky)); app.settings.updateBook { current } }
            I18n.force(I18n.RU)
        }
    }
}

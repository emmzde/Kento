package dev.kento.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.data.settings.ProfileBook
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import java.util.concurrent.LinkedBlockingQueue

/** Exercise the installed app, including the real cache decoder. Never fetch a release or open a browser. */
class UpdatePageJourneyTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private val cache get() = app.getSharedPreferences("kento.release", Context.MODE_PRIVATE)

    // No configured accounts or scheduled checks while the activity is alive. Restore both stores
    // after the activity closes, even if a Compose assertion or a launch fails.
    @get:Rule val fixture: TestRule = RuleChain.outerRule(TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                check(app.packageName == "dev.kento.app.qa")
                val previous = runBlocking { app.settings.profiles.first() }
                check(!app.settings.unreadable.value)
                val saved = cache.getString("latest", null)
                try {
                    runBlocking { app.settings.updateBook { ProfileBook() } }
                    base.evaluate()
                } finally {
                    try {
                        // A null string removes just this entry, not other preferences.
                        check(cache.edit().putString("latest", saved).commit())
                    } finally {
                        runBlocking { app.settings.updateBook { previous } }
                    }
                }
            }
        }
    }).around(ui)

    @Test fun newerReleaseLinksToTheExactApk() = checkRelease(newer = true, officialApk = true)
    @Test fun installedVersionShowsNotesButNoDownload() = checkRelease(newer = false, officialApk = true)
    @Test fun missingOfficialApkLinksToTheReleasePage() = checkRelease(newer = true, officialApk = false)

    private fun show(label: String) = ui.onNodeWithText(label).performScrollTo().assertIsDisplayed()

    // Activate only the named node, never coordinates near the manual network check.
    private fun activate(label: String) {
        show(label).performSemanticsAction(SemanticsActions.OnClick) { click -> check(click()) }
        ui.waitForIdle()
    }

    private fun checkRelease(newer: Boolean, officialApk: Boolean) {
        val installed = checkNotNull(app.packageManager.getPackageInfo(app.packageName, 0).versionName)
        val tag = if (newer) "v${installed.substringBefore('.').toInt() + 1}.0.0" else "v$installed"
        val releases = "https://github.com/emmzde/Kento/releases"
        val file = if (officialApk) "Kento.apk" else "Kento.apk.sha256"
        val download = "$releases/download/$tag/$file"
        val notes = "Заметки тестового выпуска $tag"
        val raw = """{"tag_name":"$tag","body":"$notes","assets":[{"name":"$file","browser_download_url":"$download"}]}"""
        check(cache.edit().putString("latest", raw).commit())

        val instrument = InstrumentationRegistry.getInstrumentation()
        val launches = LinkedBlockingQueue<Intent>()
        // Block every activity start, including an unexpected action or destination.
        val blocker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                launches.add(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrument.addMonitor(blocker)
        try {
            ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("История чатов").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("История чатов").performClick()
            ui.onNodeWithContentDescription("Настройки").performClick()
            ui.waitUntil(15_000) { ui.onAllNodesWithText("О приложении").fetchSemanticsNodes().isNotEmpty() }
            activate("О приложении")
            show("Kento $installed")
            show("Проверить обновления").assert(hasClickAction())
            show("Запрос к GitHub раскрывает ваш IP-адрес")
            ui.onNode(hasText("Проверять раз в неделю") and isToggleable()).assertIsOff()
            show(if (newer) "Доступно обновление: $tag" else "Обновлений нет")
            ui.onNodeWithText(if (newer) "Обновлений нет" else "Доступно обновление: $tag").assertDoesNotExist()
            ui.onNodeWithText(notes).assertDoesNotExist()
            activate("Что нового")
            show(notes)
            assertTrue("Unexpected automatic navigation", launches.isEmpty())

            if (newer) {
                ui.onNodeWithText(if (officialApk) "Перейти к выпуску" else "Скачать APK").assertDoesNotExist()
                activate(if (officialApk) "Скачать APK" else "Перейти к выпуску")
                assertEquals(1, launches.size)
                val request = launches.single()
                assertEquals(Intent.ACTION_VIEW, request.action)
                assertEquals(if (officialApk) download else "$releases/tag/$tag", request.dataString)
            } else {
                ui.onNodeWithText("Скачать APK").assertDoesNotExist()
                ui.onNodeWithText("Перейти к выпуску").assertDoesNotExist()
            }
            assertTrue("Opening the page changed the cache", cache.getString("latest", null) == raw)
        } finally {
            instrument.removeMonitor(blocker)
        }
    }
}

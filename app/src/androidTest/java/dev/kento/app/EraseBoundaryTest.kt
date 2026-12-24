package dev.kento.app

import android.content.Context
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.Settings
import java.io.File
import java.security.KeyStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*

private fun qaOnly(step: String): TestApp {
    Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("wipeQA") == step)
    val app = ApplicationProvider.getApplicationContext<TestApp>()
    check(app.packageName == "dev.kento.app.qa")
    check(Build.HARDWARE in setOf("ranchu", "goldfish"))
    return app
}

private fun settingsKeyPresent() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    .containsAlias("kento.settings.v1")

private fun markers(app: TestApp) = listOf(app.filesDir, app.cacheDir, app.noBackupFilesDir)
    .map { File(it, "kento-wipe-fixture") }

/**
 * Two explicit invocations, only on a disposable QA emulator. Android terminates the first
 * instrumentation process at the final click. The second independently verifies storage.
 */
class EraseBoundaryTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun eraseThroughBothConfirmations() {
        val app = qaOnly("erase")
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("История чатов").fetchSemanticsNodes().isNotEmpty() }
        runBlocking {
            app.settings.updateBook { ProfileBook(profiles = listOf(Settings(apiKey = "QA-ERASE-ONLY"))) }
            app.db.start("synthetic-wipe-thread", "Synthetic test content", "qa-model")
            assertNotNull(app.db.latest())
            assertEquals("QA-ERASE-ONLY", app.settings.profiles.first().active.apiKey)
        }
        assertTrue(settingsKeyPresent())
        markers(app).forEach { it.writeText("Synthetic content only"); assertTrue(it.isFile) }
        assertTrue(app.getSharedPreferences("kento.ui", Context.MODE_PRIVATE).edit().putBoolean("welcomed", true).commit())
        assertTrue(welcomed(app))
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithContentDescription("Настройки").performClick()
        ui.waitUntil(15_000) { ui.onAllNodesWithText("Поиск в настройках").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Конфиденциальность").performScrollTo().performClick()
        ui.waitUntil(15_000) { ui.onAllNodesWithText("Удалить все данные").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Удалить все данные").performScrollTo().performClick()
        ui.onNodeWithText("Продолжить").performClick()
        ui.waitUntil(15_000) { ui.onAllNodesWithText("Удалить навсегда").fetchSemanticsNodes().isNotEmpty() }
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("stream", "Verified database, encrypted profile, welcome state and files; confirming QA erase.")
        })
        ui.onNodeWithText("Удалить навсегда").performClick()
        ui.waitUntil(25_000) { ui.onAllNodesWithText("Не удалось очистить всё", substring = true).fetchSemanticsNodes().isNotEmpty() }
        fail("Android did not clear the QA package")
    }
}

class AfterEraseBoundaryTest {
    @Test fun noPrivateStateSurvivesRestart() {
        val app = qaOnly("verify")
        assertFalse(welcomed(app))
        assertFalse(settingsKeyPresent())
        assertTrue(markers(app).none { it.exists() })
        runBlocking {
            assertEquals(ProfileBook(), app.settings.profiles.first())
            assertNull(app.db.latest())
        }
        assertFalse(settingsKeyPresent())
    }
}

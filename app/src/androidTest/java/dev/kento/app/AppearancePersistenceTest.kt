package dev.kento.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.kento.core.text.I18n
import dev.kento.core.ui.Appearance
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AppearancePersistenceTest {
    @Test fun languageRequiresSuccessfulCommitAndGlassAppliesImmediately() {
        val app = ApplicationProvider.getApplicationContext<TestApp>()
        val file = "appearance-test-" + UUID.randomUUID()
        val prefs = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        fun isolated(store: SharedPreferences) = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = store
        }
        val context = isolated(prefs)
        val english = I18n.english
        val glass = Appearance.glass
        val language = if (english) I18n.RU else I18n.EN
        try {
            assertEquals(I18n.AUTO, I18n.choice(context))
            assertTrue(I18n.choose(context, language))
            assertEquals(language, I18n.choice(context))
            assertEquals(english, I18n.english) // Only an actual restart should change live strings.

            Appearance.setGlass(context, !glass)
            assertEquals(!glass, Appearance.glass)
            assertEquals(!glass, prefs.getBoolean("glass", glass))
            assertFalse(I18n.choose(isolated(FailedWrite(prefs)), I18n.AUTO))
            assertEquals(language, I18n.choice(context))
            Appearance.load(context)
            assertEquals(!glass, Appearance.glass)
        } finally {
            Appearance.setGlass(context, glass)
            // Wait for all queued apply() writes before removing this test's private file.
            assertTrue(prefs.edit().clear().commit())
            app.deleteSharedPreferences(file)
        }
    }

    /** Android updates the in-process value even if the disk write fails. */
    private class FailedWrite(private val prefs: SharedPreferences) : SharedPreferences by prefs {
        override fun edit(): SharedPreferences.Editor {
            val editor = prefs.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putString(key: String, value: String?): SharedPreferences.Editor {
                    editor.putString(key, value)
                    return this
                }

                override fun commit(): Boolean {
                    editor.apply()
                    return false
                }
            }
        }
    }
}

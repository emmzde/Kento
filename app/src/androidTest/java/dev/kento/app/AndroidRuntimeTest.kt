package dev.kento.app

import android.graphics.Color
import android.util.TypedValue
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every class of Kento initializes on Android. JVM tests run on another regex engine, locale data and class library,
 * so a top-level value that only fails here (a pattern ICU rejects) would otherwise surface as a crash in the hands of
 * the user, on the first call into its file.
 */
class AndroidRuntimeTest {
    @Test fun everyProductionClassInitializes() {
        val app = ApplicationProvider.getApplicationContext<TestApp>()
        @Suppress("DEPRECATION") val names = dalvik.system.DexFile(app.packageCodePath).entries().toList()
            .filter { it.startsWith("dev.kento.") }
        assertTrue("Found ${names.size} classes", names.size > 500)
        val loader = checkNotNull(app.javaClass.classLoader)
        val broken = names.mapNotNull { name ->
            try { Class.forName(name, true, loader); null }
            catch (e: LinkageError) {
                val cause = generateSequence<Throwable>(e) { it.cause }.last()
                // The compiler keeps a template of every reified inline function; only its inlined copies ever run.
                if (cause is UnsupportedOperationException && "reified" in cause.message.orEmpty()) null else "$name: $cause"
            }
        }
        assertTrue(broken.joinToString("\n"), broken.isEmpty())
    }

    /** Android 12+ paints the launch screen with windowBackground only if it is a resource, otherwise with system white. */
    @Test fun launchScreenIsBlackInTheLightSystemTheme() {
        val app = ApplicationProvider.getApplicationContext<TestApp>()
        val theme = app.resources.newTheme().apply { applyStyle(app.applicationInfo.theme, true) }
        val background = TypedValue()
        assertTrue(theme.resolveAttribute(android.R.attr.windowBackground, background, true))
        assertNotEquals("windowBackground is a literal color", 0, background.resourceId)
        assertEquals(Color.BLACK, background.data)
    }
}

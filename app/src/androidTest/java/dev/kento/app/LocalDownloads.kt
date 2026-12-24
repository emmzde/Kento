package dev.kento.app

import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.regex.Pattern

/** Opt-in checks only: don't proceed on a phone, remote target, or a non-Downloads folder. */
internal fun UiDevice.saveInEmulatorDownloads(name: String, host: String) {
    require(host == "dev.kento.app.qa" && name.matches(Regex("""Kento-s(11|19)-[a-f0-9]{8}\.(pdf|txt)""")))
    check(executeShellCommand("getprop ro.kernel.qemu").trim() == "1") { "Not a QA emulator" }
    val pickers = setOf("com.android.documentsui", "com.google.android.documentsui")
    check(wait(Until.hasObject(By.pkg(Pattern.compile("""com\.(google\.)?android\.documentsui"""))), 15_000))
    waitForIdle()
    check(currentPackageName in pickers)
    val title = checkNotNull(wait(Until.findObject(By.clazz("android.widget.EditText")), 10_000))
    val downloads = By.text(Pattern.compile("(?iu)(downloads|загрузки)"))
    check(hasObject(downloads)) { "Local Downloads not selected" }
    title.text = name
    waitForIdle()
    check(currentPackageName in pickers && hasObject(downloads) && title.text == name)
    val save = checkNotNull(findObject(By.text(Pattern.compile("(?iu)(save|сохранить)"))))
    check(save.isEnabled)
    save.click()
    check(wait(Until.hasObject(By.pkg(host)), 20_000)) { "Save dialog has not closed" }
}

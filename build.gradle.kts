plugins {
    alias(libs.plugins.android.app) apply false
    alias(libs.plugins.android.lib) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}

// Explicit maintainer action only. CI and normal builds use the reviewed, checked-in snapshot.
tasks.register<Exec>("refreshModelDirectory") {
    group = "maintenance"
    description = "Check licenses and refresh the packaged models.dev and LiteLLM metadata"
    commandLine(if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3", "tools/update_models.py")
}

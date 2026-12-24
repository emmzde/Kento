plugins {
    alias(libs.plugins.android.lib)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}
apply(from = rootProject.file("gradle/media-assets.gradle.kts"))
android {
    ndkVersion = "26.3.11579264"
    externalNativeBuild.cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" }
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/mediaAssets"))
    androidResources.noCompress += "bin"
    namespace = "dev.kento.data"
    compileSdk = 36
    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
        minSdk = 26
        externalNativeBuild.cmake.arguments += listOf("-DANDROID_STL=c++_static")
        // Matches the ABIs the app packages; skips compiling whisper.cpp for 32-bit x86.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    api(project(":core:text"))
    api(project(":llm"))
    implementation(libs.tesseract)
    implementation(libs.pdfbox)
    implementation(libs.exifinterface)
    api(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.datastore)
    api(libs.json)
    implementation(libs.jsoup)
    implementation(libs.work)
    api(libs.okhttp)
    api(libs.coroutines)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}

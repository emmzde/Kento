plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
}

kotlin { jvmToolchain(17) }

dependencies {
    api(libs.json)
    api(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}

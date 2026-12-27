plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":core-model"))
    api(libs.kotlinx.serialization.json)

    testImplementation(project(":core-obd"))
    testImplementation(libs.junit)
    testImplementation(libs.truth)
}

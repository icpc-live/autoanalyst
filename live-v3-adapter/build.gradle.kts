plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(project(":api-model"))
    api(libs.live.core)
}

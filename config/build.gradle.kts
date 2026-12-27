plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(kotlin("reflect"))
    api(libs.coroutines)
    api(libs.hoplite.core)
    api(libs.hoplite.yaml)
    api(libs.snakeyaml)
}

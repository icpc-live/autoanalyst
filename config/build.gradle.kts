plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(kotlin("reflect"))
    api(libs.coroutines)
    implementation(libs.slf4j)
    api(libs.hoplite.core)
    api(libs.hoplite.yaml)
    api(libs.snakeyaml)
}

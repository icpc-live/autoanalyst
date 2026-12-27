plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(project(":api-model"))
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.json)
}

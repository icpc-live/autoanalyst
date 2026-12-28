plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

application {
    mainClass = "org.icpclive.autoanalyst.analyzer.MainKt"
}

dependencies {
    implementation(project(":api-client"))
    implementation(project(":config"))
    implementation(libs.coroutines)
    implementation(libs.ktor.client.cio)
    implementation(libs.slf4j)
    runtimeOnly(libs.logback.classic)
}

tasks.named<JavaExec>("run") {
    workingDir(rootDir)
    systemProperty("logback.configurationFile", "logback-local.xml")
}

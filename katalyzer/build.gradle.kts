plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

application {
    mainClass = "org.icpclive.autoanalyst.katalyzer.MainKt"
}

dependencies {
    implementation(project(":api-client"))
    implementation(project(":live-v3-adapter"))
    implementation(project(":config"))
    implementation(libs.coroutines)
    implementation(libs.slf4j)
    runtimeOnly(libs.logback.classic)
}

tasks.named<JavaExec>("run") {
    workingDir(rootDir)
    systemProperty("logback.configurationFile", "logback-local.xml")
}

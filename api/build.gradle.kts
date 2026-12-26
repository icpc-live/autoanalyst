plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

application {
    mainClass = "org.icpclive.autoanalyst.api.MainKt"
}

dependencies {
    implementation(libs.ktor.server.netty)
    implementation(libs.hoplite.core)
    implementation(libs.hoplite.yaml)
    implementation(libs.snakeyaml)
    runtimeOnly(libs.logback.classic)
}

tasks.named<JavaExec>("run") {
    workingDir(rootDir)
    systemProperty("logback.configurationFile", "logback-local.xml")
}

tasks.test {
    dependsOn(tasks.installDist)
    systemProperty("api.home", tasks.installDist.get().destinationDir)
}

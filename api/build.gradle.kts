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
    implementation(libs.jdbi.core)
    implementation(libs.hikari)
    implementation(libs.postgresql)
    implementation(libs.flyway.core)
    runtimeOnly(libs.flyway.postgres)
    runtimeOnly(libs.logback.classic)

    testImplementation(libs.zonky) {
        exclude(group = "io.zonky.test.postgres")
    }
    testRuntimeOnly(libs.postgres.linux)
    testRuntimeOnly(libs.postgres.mac)
}

tasks.processResources {
    // A versioned baseline makes Flyway check the schema checksum on every startup.
    filesMatching("schema.sql") {
        path = "db/migration/V1__schema.sql"
    }
}

tasks.named<JavaExec>("run") {
    workingDir(rootDir)
    systemProperty("logback.configurationFile", "logback-local.xml")
}

tasks.test {
    useJUnitPlatform { excludeTags("integration") }
}

val integrationTest = tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "Run PostgreSQL and packaged API tests."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
    dependsOn(tasks.installDist)
    systemProperty("api.home", tasks.installDist.get().destinationDir)
    shouldRunAfter(tasks.test)
}

tasks.check {
    dependsOn(integrationTest)
}

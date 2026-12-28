plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

application {
    mainClass = "org.icpclive.autoanalyst.api.MainKt"
}

val swaggerAssets = configurations.create("swaggerAssets") { isTransitive = false }

dependencies {
    implementation(project(":api-model"))
    implementation(project(":live-v3-adapter"))
    implementation(libs.live.clics)
    implementation(libs.live.events)
    implementation(libs.live.ktor)
    implementation(libs.ktor.client.cio)
    runtimeOnly(libs.live.codeforces)
    runtimeOnly(libs.live.pcms)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.routing.openapi)
    implementation(libs.ktor.serialization.json)
    swaggerAssets(libs.swagger.ui)
    implementation(project(":config"))
    implementation(libs.jdbi.core)
    implementation(libs.hikari)
    implementation(libs.postgresql)
    implementation(libs.flyway.core)
    runtimeOnly(libs.flyway.postgres)
    runtimeOnly(libs.logback.classic)

    testImplementation(project(":api-client"))
    testImplementation(libs.zonky) {
        exclude(group = "io.zonky.test.postgres")
    }
    testRuntimeOnly(libs.postgres.linux)
    testRuntimeOnly(libs.postgres.mac)
}

tasks.processResources {
    from({ zipTree(swaggerAssets.singleFile) }) {
        include("META-INF/resources/webjars/swagger-ui/*/swagger-ui.css")
        include("META-INF/resources/webjars/swagger-ui/*/swagger-ui-bundle.js")
        include("META-INF/resources/webjars/swagger-ui/*/swagger-ui-bundle.js.LICENSE.txt")
        includeEmptyDirs = false
        eachFile { path = "swagger/$name" }
    }
    // A versioned baseline makes Flyway check the schema checksum on every startup.
    filesMatching("schema.sql") {
        path = "db/migration/V1__schema.sql"
    }
}

tasks.named<JavaExec>("run") {
    workingDir(rootDir)
    systemProperty("logback.configurationFile", "logback-local.xml")
}

tasks.processTestResources {
    from(rootProject.file("tests/e2e/contest.ndjson"))
    from(rootProject.file("tests/e2e/pcms.xml"))
    from(rootProject.file("examples/config/cds/advanced.json"))
    from(rootProject.file("examples/config/cds/settings.json"))
    from(rootProject.file("examples/config/workers/main.yaml"))
}

tasks.test {
    useJUnitPlatform { excludeTags("integration") }
}

val integrationTest = tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "Run PostgreSQL and packaged API tests."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
        excludeTags("spec", "browser")
    }
    dependsOn(tasks.installDist, ":katalyzer:installDist")
    val workerHome = rootProject.file("katalyzer/build/install/katalyzer")
    inputs.dir(workerHome)
    systemProperty("katalyzer.home", workerHome)
    systemProperty("api.home", tasks.installDist.get().destinationDir)
    shouldRunAfter(tasks.test)
}

tasks.check {
    dependsOn(integrationTest)
}

tasks.register<Test>("exportOpenApi") {
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("spec") }
    dependsOn(tasks.installDist)
    val spec = layout.buildDirectory.file("openapi.json")
    outputs.file(spec)
    systemProperty("spec.output", spec.get().asFile)
    systemProperty("api.home", tasks.installDist.get().destinationDir)
}

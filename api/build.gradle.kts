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
    from(rootProject.file("docs/recovery")) { into("recovery") }
    from(rootProject.file("tests/e2e/contest.ndjson"))
    from(rootProject.file("tests/e2e/pcms.xml"))
    from(rootProject.file("examples/config/cds/advanced.json"))
    from(rootProject.file("examples/config/cds/settings.json"))
    from(rootProject.file("examples/config/workers/main.yaml"))
    from(rootProject.file("examples/config/workers/sources.yaml"))
    from(rootProject.file("examples/config/recomputation/small-fix.yaml"))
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
        excludeTags("spec", "browser", "rehearsal")
    }
    dependsOn(tasks.installDist, ":katalyzer:installDist")
    val workerHome = rootProject.file("katalyzer/build/install/katalyzer")
    inputs.dir(workerHome)
    systemProperty("katalyzer.home", workerHome)
    systemProperty("api.home", tasks.installDist.get().destinationDir)
    shouldRunAfter(tasks.test)
}

val e2eTest = tasks.register<Test>("e2eTest") {
    group = "verification"
    description = "Run packaged iCAT, API and Katalyzer against the reference contest in Chromium."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("browser") }
    systemProperty("release.root", rootDir)
    for (part in listOf("api", "katalyzer", "code-analyzer", "icat")) {
        dependsOn(":$part:distZip")
        inputs.file(rootProject.file("$part/build/distributions/$part.zip"))
    }
    for (path in listOf("deploy", "tests/release", "examples/config")) {
        inputs.dir(rootProject.file(path))
    }
    inputs.file(rootProject.file("gradle/libs.versions.toml"))
    inputs.file(rootProject.file("docs/generation-recovery.md"))
    dependsOn(tasks.installDist, ":katalyzer:installDist", ":icat:bundle", ":icat:installBrowser")
    val workerHome = rootProject.file("katalyzer/build/install/katalyzer")
    dependsOn(":code-analyzer:installDist")
    val analyzerHome = rootProject.file("code-analyzer/build/install/code-analyzer")
    inputs.dir(analyzerHome)
    systemProperty("analyzer.home", analyzerHome)
    val frontend = rootProject.file("icat")
    inputs.dir(workerHome)
    inputs.dir(frontend.resolve("e2e"))
    inputs.dir(frontend.resolve("build/dist"))
    inputs.file(frontend.resolve("playwright.config.ts"))
    systemProperty("katalyzer.home", workerHome)
    systemProperty("api.home", tasks.installDist.get().destinationDir)
    systemProperty("icat.home", frontend)
    shouldRunAfter(integrationTest)
}

tasks.check {
    dependsOn(integrationTest, e2eTest)
}

// Deliberately separate from check. Packaging needs committed inputs and the
// rehearsal starts every application, crashes a worker and rebuilds the contest.
tasks.register<Test>("contestRehearsal") {
    group = "verification"
    description = "Rehearse the committed release on one host with local CLICS, PostgreSQL, Git and Chromium."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("rehearsal") }
    outputs.upToDateWhen { false }
    testLogging.showStandardStreams = true
    systemProperty("release.root", rootDir)
    providers.gradleProperty("previousKatalyzer").orNull?.let {
        systemProperty("previous.katalyzer", rootProject.file(it))
    }
    dependsOn(":api:distZip", ":katalyzer:distZip", ":code-analyzer:distZip", ":icat:distZip", ":icat:installBrowser")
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

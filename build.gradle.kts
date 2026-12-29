import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    base
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

val ktlint = configurations.create("ktlint") {
    attributes.attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.SHADOWED))
}

dependencies {
    ktlint(libs.ktlint)
}

fun kotlinStyleTask(name: String, format: Boolean) = tasks.register<JavaExec>(name) {
    group = "verification"
    description = if (format) "Format Kotlin sources and Gradle scripts." else "Check Kotlin style."
    classpath = ktlint
    mainClass = "com.pinterest.ktlint.Main"
    if (format) {
        jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED")
        args("--format")
    }
    args("--relative", "*.gradle.kts", "*/build.gradle.kts", "*/src/**/*.kt")
}

kotlinStyleTask("format", format = true)
val lint = kotlinStyleTask("lint", format = false)

tasks.check {
    dependsOn(lint)
}

val releaseComponents = listOf("api", "katalyzer", "code-analyzer", "icat")
for (name in releaseComponents + "bundle") {
    val parts = if (name == "bundle") releaseComponents else listOf(name)
    val suffix = name.split("-").joinToString("") { it.replaceFirstChar(Char::uppercase) }
    tasks.register<Exec>("release$suffix") {
        group = "distribution"
        description = "Package $name with verified Git revisions and deployment tools."
        dependsOn(parts.map { ":$it:distZip" })
        val config = providers.gradleProperty("contestConfig")
        val live = providers.gradleProperty("liveV3Path")
        doFirst {
            require(config.isPresent) { "Supply -PcontestConfig=/path/to/committed/config" }
            commandLine("python3", "-B", "deploy/package.py", name, file(config.get()))
            if (live.isPresent) args(file(live.get()))
        }
    }
}

subprojects {
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(21)
        }

        dependencies {
            "testImplementation"(platform(libs.junit.bom))
            "testImplementation"(libs.kotlin.test.junit5)
            "testRuntimeOnly"(libs.junit.jupiter.engine)
            "testRuntimeOnly"(libs.junit.platform.launcher)
        }

        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
        }
        val compilation = tasks.withType<KotlinJvmCompile>()
        lint.configure { dependsOn(compilation) }
    }
}

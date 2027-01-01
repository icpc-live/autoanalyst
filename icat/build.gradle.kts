plugins { base }

val npmInstall = tasks.register<Exec>("npmInstall") {
    inputs.files("package.json", "package-lock.json", "node.sh")
    outputs.dir("node_modules")
    commandLine("sh", "node.sh", "ci", "--ignore-scripts")
}

fun npmTask(name: String, vararg args: String) = tasks.register<Exec>(name) {
    dependsOn(npmInstall)
    commandLine("sh", "node.sh", "run", *args)
}

val frontend = npmTask("bundle", "build")
frontend.configure {
    inputs.files("index.html", "vite.config.ts", "tsconfig.json", "package-lock.json")
    inputs.dir("src")
    outputs.dir("build/dist")
}

val distZip = tasks.register<Zip>("distZip") {
    dependsOn(frontend)
    archiveFileName.set("icat.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    into("icat") { from(layout.buildDirectory.dir("dist")) }
}

tasks.assemble { dependsOn(distZip) }

val lint = npmTask("lint", "lint")
val test = npmTask("test", "test")
val types = npmTask("generateApiTypes", "generate")
val freshness = npmTask("checkApiTypes", "generate", "--", "--check")
for (task in listOf(types, freshness)) {
    task.configure { dependsOn(":api:exportOpenApi") }
}

tasks.check { dependsOn(test, lint, freshness) }

npmTask("installBrowser", "install-browser")
npmTask("format", "format")

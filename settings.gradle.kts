rootProject.name = "autoanalyst"
include("code-analyzer", "icat", "api", "api-model", "api-client", "config", "katalyzer", "live-v3-adapter")

providers.gradleProperty("liveV3Path").orNull?.let { checkout ->
    includeBuild(checkout) {
        dependencySubstitution {
            val group = "com.github.icpc.live-v3:org.icpclive.cds"
            substitute(module("$group.core")).using(project(":cds:core"))
            substitute(module("$group.clics-api")).using(project(":clics-api"))
            substitute(module("$group.ktor")).using(project(":cds:ktor"))
            for (plugin in listOf("clics", "codeforces", "pcms")) {
                substitute(module("$group.$plugin")).using(project(":cds:plugins:$plugin"))
            }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        exclusiveContent {
            forRepository { maven("https://jitpack.io") }
            filter { includeGroup("com.github.icpc.live-v3") }
        }
    }
}

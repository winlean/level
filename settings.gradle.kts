pluginManagement {
    repositories {
        val repoCatalog = rootDir.resolve("gradle/repositories.txt").readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.contains('=') }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        listOf("aliyun-plugins", "aliyun-public", "jetbrains-cache")
            .forEach { maven(repoCatalog.getValue(it)) }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenLocal()
        val repoCatalog = rootDir.resolve("gradle/repositories.txt").readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.contains('=') }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        listOf("aliyun-public", "jetbrains-cache", "maven-central")
            .forEach { maven(repoCatalog.getValue(it)) }
    }
}

rootProject.name = "level"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(":level-api")
include(":level-core")
include(":level-gradle-plugin")
include(":level-rules-sample")
include(":sample-app")

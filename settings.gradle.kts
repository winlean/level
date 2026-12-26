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
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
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

val standaloneRuleModules = listOf(
    "level-rule-no-swallow-cancellation",
    "level-rule-no-global-scope",
    "level-rule-non-cancellable-cleanup",
    "level-rule-no-catch-throwable",
    "level-rule-no-div-by-zero",
    "level-rule-require-and-check",
    "level-rule-contracts"
)

for (ruleModule in standaloneRuleModules) {
    include(":$ruleModule")
    project(":$ruleModule").projectDir = file("rules/$ruleModule")
}

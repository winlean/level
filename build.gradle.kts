import org.gradle.api.publish.PublishingExtension

plugins {
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
}

allprojects {
    group = "com.zxhhyj"
    version = providers.gradleProperty("releaseVersion").orNull ?: "0.1.0-SNAPSHOT"
}

val publicReleaseModules = setOf(
    "level-api",
    "level-core",
    "level-gradle-plugin",
    "level-rule-no-swallow-cancellation",
    "level-rule-no-global-scope",
    "level-rule-non-cancellable-cleanup",
    "level-rule-no-catch-throwable",
    "level-rule-no-div-by-zero",
    "level-rule-require-and-check",
    "level-rule-contracts"
)

subprojects {
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "testRepo"
                    url = rootProject.layout.buildDirectory.dir("test-maven-repo").get().asFile.toURI()
                }
                val rawRepoDir = providers.gradleProperty("mavenRepoDir").orNull
                if (!rawRepoDir.isNullOrBlank() && project.name in publicReleaseModules) {
                    maven {
                        name = "staticRepo"
                        val dirFile = java.io.File(rawRepoDir)
                        url = (if (dirFile.isAbsolute) dirFile else rootProject.file(rawRepoDir)).toURI()
                    }
                }
            }
        }
    }
}

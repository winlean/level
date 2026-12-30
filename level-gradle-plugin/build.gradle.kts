plugins {
    alias(libs.plugins.kotlinJvm)
    `java-gradle-plugin`
    `maven-publish`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":level-api"))
    implementation(libs.kotlin.gradle.plugin.api)
    compileOnly(libs.kotlin.gradle.plugin)

    testImplementation(libs.kotlin.test)
    testImplementation(gradleTestKit())
    testImplementation(libs.kotlin.gradle.plugin)
}

gradlePlugin {
    plugins {
        create("level") {
            id = "com.zxhhyj.level"
            implementationClass = "com.zxhhyj.level.gradle.LevelGradlePlugin"
            displayName = "Level Kotlin Compiler Plugin"
            description = "Extensible K2 capability kernel for formal contracts, SMT proofs, and flow rules."
        }
    }
}

tasks.jar {
    manifest {
        attributes("Implementation-Version" to project.version.toString())
    }
}

tasks.test {
    useJUnitPlatform()
    dependsOn(
        ":level-api:publishAllPublicationsToTestRepoRepository",
        ":level-core:publishAllPublicationsToTestRepoRepository",
        ":level-rules-sample:publishAllPublicationsToTestRepoRepository",
        ":level-gradle-plugin:publishAllPublicationsToTestRepoRepository"
    )
    systemProperty(
        "level.test.repo",
        rootProject.layout.buildDirectory.dir("test-maven-repo").get().asFile.absolutePath
    )
    systemProperty("level.version", project.version.toString())
}

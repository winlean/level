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
    // 官方规则类随插件进入构建脚本 classpath，构建脚本才能 import 规则类并以其 RuleRef 启用规则。
    // Official rule classes ship with the plugin so build scripts can import them and enable rules via their RuleRefs.
    implementation(project(":level-rule-contracts"))
    implementation(project(":level-rule-no-catch-throwable"))
    implementation(project(":level-rule-no-div-by-zero"))
    implementation(project(":level-rule-no-global-scope"))
    implementation(project(":level-rule-no-swallow-cancellation"))
    implementation(project(":level-rule-non-cancellable-cleanup"))
    implementation(project(":level-rule-require-and-check"))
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
        ":level-rule-contracts:publishAllPublicationsToTestRepoRepository",
        ":level-rule-no-catch-throwable:publishAllPublicationsToTestRepoRepository",
        ":level-rule-no-div-by-zero:publishAllPublicationsToTestRepoRepository",
        ":level-rule-no-global-scope:publishAllPublicationsToTestRepoRepository",
        ":level-rule-no-swallow-cancellation:publishAllPublicationsToTestRepoRepository",
        ":level-rule-non-cancellable-cleanup:publishAllPublicationsToTestRepoRepository",
        ":level-rule-require-and-check:publishAllPublicationsToTestRepoRepository",
        ":level-gradle-plugin:publishAllPublicationsToTestRepoRepository"
    )
    systemProperty(
        "level.test.repo",
        rootProject.layout.buildDirectory.dir("test-maven-repo").get().asFile.absolutePath
    )
    systemProperty("level.version", project.version.toString())
}

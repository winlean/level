plugins {
    alias(libs.plugins.kotlinJvm)
    `maven-publish`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":level-api"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlin.test)
    testImplementation(project(":level-core"))
    testImplementation(libs.kotlin.compiler.embeddable)
}

tasks.test {
    useJUnitPlatform()
    dependsOn(tasks.jar, ":level-core:jar", ":level-api:jvmJar")
    systemProperty("level.core.jar", project(":level-core").tasks.named<Jar>("jar").get().archiveFile.get().asFile.absolutePath)
    systemProperty("level.api.jar", project(":level-api").tasks.named<Jar>("jvmJar").get().archiveFile.get().asFile.absolutePath)
    systemProperty("level.rules.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}

plugins {
    alias(libs.plugins.kotlinJvm)
    `maven-publish`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":level-api"))
    compileOnly(libs.kotlin.compiler.embeddable)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.compiler.embeddable)
    testImplementation(libs.kotlinx.coroutines.core)
}

tasks.test {
    useJUnitPlatform()
    dependsOn(tasks.jar, ":level-api:jvmJar")
    systemProperty("level.core.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
    systemProperty("level.api.jar", project(":level-api").tasks.named<Jar>("jvmJar").get().archiveFile.get().asFile.absolutePath)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}

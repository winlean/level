import org.gradle.jvm.tasks.Jar
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

evaluationDependsOn(":level-api")
evaluationDependsOn(":level-core")
evaluationDependsOn(":level-rules-sample")

plugins {
    alias(libs.plugins.kotlinJvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":level-api"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlin.test)
}

val apiJar = project(":level-api").tasks.named<Jar>("jvmJar")
val coreJar = project(":level-core").tasks.named<Jar>("jar")
val rulesJar = project(":level-rules-sample").tasks.named<Jar>("jar")
val coroutinesRuntime = configurations.named("compileClasspath")

tasks.withType<KotlinCompile>().configureEach {
    dependsOn(apiJar, coreJar, rulesJar)
    compilerOptions {
        val pluginClasspath = listOf(
            apiJar.get().archiveFile.get().asFile.absolutePath,
            coreJar.get().archiveFile.get().asFile.absolutePath,
            rulesJar.get().archiveFile.get().asFile.absolutePath,
        ) + coroutinesRuntime.get().files
            .filter { it.name.contains("kotlinx-coroutines") }
            .map { it.absolutePath }

        pluginClasspath.forEach { jarPath ->
            freeCompilerArgs.add("-Xplugin=$jarPath")
        }
        freeCompilerArgs.addAll(
            "-P", "plugin:com.zxhhyj.level:rule=com.zxhhyj.level.samples.CoroutineRules.noSwallowCancellation:ERROR",
            "-P", "plugin:com.zxhhyj.level:rule=com.zxhhyj.level.samples.SafetyRules.requireAndCheck:ERROR",
            "-P", "plugin:com.zxhhyj.level:rule=com.zxhhyj.level.samples.SafetyRules.noDivByZero:ERROR",
            "-P", "plugin:com.zxhhyj.level:rule=com.zxhhyj.level.samples.BusinessFlowRules.ticketNeedsEntitlement:ERROR",
            "-P", "plugin:com.zxhhyj.level:rule=com.zxhhyj.level.samples.FormalContractRules.loopAndPostcondition:ERROR",
            "-P", "plugin:com.zxhhyj.level:rule=com.zxhhyj.level.samples.FormalTheoremRules.natAddZeroRight:ERROR",
            "-P", "plugin:com.zxhhyj.level:rule=com.zxhhyj.level.samples.FormalTheoremRules.natAddComm:ERROR",
        )
    }
}

tasks.test {
    useJUnitPlatform()
}

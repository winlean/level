@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    `maven-publish`
}

kotlin {
    applyDefaultHierarchyTemplate()
    jvmToolchain(17)

    jvm()
    js { nodejs() }
    wasmJs { nodejs() }
    wasmWasi { nodejs() }

    macosArm64()
    iosArm64()
    iosSimulatorArm64()
    tvosArm64()
    tvosSimulatorArm64()
    watchosArm64()
    watchosSimulatorArm64()
    linuxX64()
    linuxArm64()
    mingwX64()
    androidNativeArm64()
    androidNativeX64()

    sourceSets {
        val commonMain = getByName("commonMain")
        val nonJvmMain = create("nonJvmMain") {
            dependsOn(commonMain)
        }
        jsMain.get().dependsOn(nonJvmMain)
        wasmJsMain.get().dependsOn(nonJvmMain)
        wasmWasiMain.get().dependsOn(nonJvmMain)
        nativeMain.get().dependsOn(nonJvmMain)

        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
    }
}

val hasXcode = runCatching {
    ProcessBuilder("xcrun", "xcodebuild", "-version").start().waitFor() == 0
}.getOrDefault(false)

if (!hasXcode) {
    val appleTargets = listOf(
        "MacosArm64", "IosArm64", "IosSimulatorArm64",
        "TvosArm64", "TvosSimulatorArm64", "WatchosArm64", "WatchosSimulatorArm64"
    )
    val appleTestTaskNames = appleTargets.flatMap { target ->
        listOf(
            "linkDebugTest$target",
            "${target.replaceFirstChar(Char::lowercase)}Test"
        )
    }.toSet()
    tasks.configureEach {
        if (name in appleTestTaskNames) {
            enabled = false
        }
    }
}

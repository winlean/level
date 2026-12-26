# Level

**Level** 是一个可扩展的 Kotlin K2 编译期能力内核（`com.zxhhyj:level-*`）：内核只提供控制流、符号执行、SMT 数学证明与符号匹配能力，不包含硬编码规则；所有规则通过外部无字符串 DSL 扩展包编写并挂载。

仓库地址：https://github.com/winlean/level

## 模块

对外发布的纯底层底座（不含任何内置规则）：
- `level-api`（KMP 全平台）：契约原语（`invariant`、`ensures`、`forAll`）与规则/定理编写强类型 DSL（`LevelRulePack`、`flowRule`、`symbolicRule`、`theorem`、`CallableRef`、`TypeRef`）
- `level-core`（JVM 编译器插件）：K2 IR 分析与证明内核（`LevelCompilerPluginRegistrar`、`FlowAnalyzer`、`SymbolicAnalyzer`、`SmtSolver`、`CicKernel`、`TacticEngine`），支持 JVM / Android / JS / Wasm / Native 全平台编译目标
- `level-gradle-plugin`（Gradle 插件）：提供 `id("com.zxhhyj.level")`、`levelRule(...)` 与 `level { ... }` DSL，自动接入 JVM 与 KMP 所有编译目标

独立可选通用规则包（每条规则独立一个制品，需显式通过 `levelRule(...)` 引入，内核不捆绑分发）：
- `com.zxhhyj:level-rule-no-swallow-cancellation`：禁止在 `suspend` 函数/lambda 中用 `catch` 或 `runCatching` 吞掉 `CancellationException`
- `com.zxhhyj:level-rule-no-global-scope`：禁止使用 `GlobalScope.launch` / `GlobalScope.async`
- `com.zxhhyj:level-rule-no-div-by-zero`：整型除零/模零检查（默认仅报告存在具体反例的错误）
- `com.zxhhyj:level-rule-require-and-check`：校验 `check(...)` 及被调函数头部的 `require(...)` 前置条件
- `com.zxhhyj:level-rule-contracts`：校验 `invariant { ... }` 循环不变量与 `ensures { ... }` 后置条件

本地示例与测试（不对外发布）：
- `level-rules-sample`：外部规则与定理扩展写法示例
- `sample-app`：启用 `level` 进行编译期验证的示例模块

## Kotlin Multiplatform 使用方式

在 KMP 工程中应用 `id("com.zxhhyj.level")` 即可覆盖 `commonMain` 及各目标平台（`jvm`、`android`、`js`、`wasmJs`、`wasmWasi`、`macos*`、`ios*`、`tvos*`、`watchos*`、`linux*`、`mingwX64`、`androidNative*` 等）的 K2 IR 编译：

```kotlin
plugins {
    kotlin("multiplatform")
    id("com.zxhhyj.level")
}

kotlin {
    jvm()
    // iosArm64(), js(), wasmJs(), linuxX64() ...

    sourceSets {
        commonMain.dependencies {
            // 可选：在 commonMain 中使用 invariant / ensures / forAll 时引入
            implementation("com.zxhhyj:level-api:<version>")
        }
    }
}

dependencies {
    // 挂载你自己编写的规则模块或外部规则库（level 本身不内置规则）
    levelRule(project(":my-rules"))
}
```

## 快速示例

```kotlin
object CoroutineRules : LevelRulePack() {
    val noSwallowCancellation by flowRule {
        where { fn.isSuspend }

        onTryCatch { tryCatch ->
            if (!tryCatch.tryBlock.hasSuspendCall) return@onTryCatch

            for (clause in tryCatch.catches) {
                if (!clause.canCatch<CancellationException>()) continue
                if (tryCatch.alreadyRethrowsBefore<CancellationException>(clause)) break

                val safe = clause.forAllExitPaths(
                    assume = clause.exception?.isTypeOf(CancellationException::class)
                ) { path ->
                    path.exitsByThrowing(clause.exception) ||
                        path.exitsByThrowing<CancellationException>() ||
                        path.calls(CoroutineContext::ensureActive) ||
                        path.calls(CoroutineScope::ensureActive)
                }

                if (!safe) {
                    report(
                        at = clause.element,
                        message = "Catch block may swallow CancellationException; rethrow it or call ensureActive()."
                    )
                }
            }
        }
    }
}
```

## 非正式版本分发（GitHub Pages 静态 Maven 仓库）

非正式版本（如 `0.1.0-SNAPSHOT`、`0.1.0-alpha.1`）通过 GitHub Actions 发布到本仓库的 `maven-repo` 分支，配合 GitHub Pages 提供免登录公开 Maven 源：

- GitHub 仓库开启方式：`Settings -> Pages -> Deploy from a branch`，分支选择 `maven-repo`（目录 `/`）。
- 仓库地址：`https://winlean.github.io/level`

### 消费端配置

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        maven("https://winlean.github.io/level")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        maven("https://winlean.github.io/level")
        mavenCentral()
    }
}
```

```kotlin
// build.gradle.kts
plugins {
    kotlin("multiplatform")
    id("com.zxhhyj.level") version "0.1.0-SNAPSHOT"
}

dependencies {
    // 按需单独引入通用规则包，或挂载自定义规则模块
    levelRule("com.zxhhyj:level-rule-no-swallow-cancellation:0.1.0-SNAPSHOT")
    levelRule("com.zxhhyj:level-rule-no-global-scope:0.1.0-SNAPSHOT")
    levelRule("com.zxhhyj:level-rule-no-div-by-zero:0.1.0-SNAPSHOT")
    levelRule("com.zxhhyj:level-rule-require-and-check:0.1.0-SNAPSHOT")
}
```

### 发布与删除版本

- **自动/手动发包**：推送到 `main` 会自动发布 `0.1.0-SNAPSHOT`；也可在 GitHub Actions 手动运行 `Publish Static Maven Repo` 指定任意非正式版本号（发布 `SNAPSHOT` 前会自动清理旧时间戳构建避免分支膨胀）。
- **手动删包**：在 GitHub Actions 运行 `Delete Static Maven Version`，填写版本号（如 `0.1.0-SNAPSHOT`）和目标坐标（默认 `all`，或指定 `groupId:artifactId`），会自动删除版本目录并更新 `maven-metadata.xml` 及其校验文件。
- **本地输出测试**：

```bash
./gradlew publishAllPublicationsToStaticRepoRepository \
  -PreleaseVersion=0.1.0-SNAPSHOT \
  -PmavenRepoDir=build/static-maven-repo
```

## 验证命令

```bash
./gradlew check
```

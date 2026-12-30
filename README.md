# Level

**Level** 是一个基于 Kotlin K2 IR 的编译期静态分析与形式化验证内核。

内核本身不包含硬编码规则——它提供控制流分析、符号执行、SMT 求解（含 Z3 回退）与 CIC 定理证明能力；所有检查规则均通过无字符串的强类型 Kotlin DSL 编写并按需挂载，覆盖 JVM 与 Kotlin Multiplatform 全编译目标。

## 编译期能做什么？

以官方规则包 `level-rule-no-swallow-cancellation` 为例，在 `./gradlew compileKotlin` 阶段直接拦截会吞掉协程取消信号的写法：

```kotlin
// ❌ 编译期报错：runCatching swallows CancellationException inside suspend functions.
suspend fun fetchWithRunCatching(): Result<String> = runCatching {
    delay(10)
    "ok"
}

// ❌ 编译期报错：Catch block may swallow CancellationException; rethrow it or call ensureActive().
suspend fun fetchUnsafe(): String? = try {
    delay(10)
    "ok"
} catch (_: Exception) {
    null
}

// ✅ 显式重抛 CancellationException（或调用 ensureActive()），编译期验证通过
suspend fun fetchSafe(): String? = try {
    delay(10)
    "ok"
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
```

配合 `level-rule-no-div-by-zero`、`level-rule-contracts` 等规则包，也可在编译期进行 SMT 除零检查与契约静态证明（完整案例见 [ClaudesCycles.kt](sample-app/src/main/kotlin/sample/ClaudesCycles.kt)）：

```kotlin
fun wrapIncrement(coord: Int, m: Int): Int {
    require(m >= 3 && coord >= 0 && coord < m)
    return ensures((coord + 1) % m) { res -> res >= 0 && res < m }
}
```

---

## 快速接入

当前快照版本从 https://winlean.github.io/level 获取（Kotlin `2.4.21` / JDK 17+）：

**1. 添加仓库（`settings.gradle.kts`）**

```kotlin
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

**2. 应用插件并按需挂载规则包（`build.gradle.kts`）**

适用于 JVM 与 KMP 工程（`id("com.zxhhyj.level")` 会自动接入 `commonMain` 及所有激活的 JVM / JS / Wasm / Native 编译目标）：

```kotlin
plugins {
    kotlin("multiplatform") // 或 kotlin("jvm")
    id("com.zxhhyj.level") version "0.1.0-SNAPSHOT"
}

kotlin {
    jvm()
    // iosArm64(), js(), wasmJs(), linuxX64() ...

    sourceSets {
        commonMain.dependencies {
            // 可选：仅当代码中使用 invariant / ensures / forAll 契约原语时需要
            implementation("com.zxhhyj:level-api:0.1.0-SNAPSHOT")
        }
    }
}

dependencies {
    // 按需挂载官方规则包（其余规则包见下表）或自定义规则模块 levelRule(project(":my-rules"))
    levelRule("com.zxhhyj:level-rule-no-swallow-cancellation:0.1.0-SNAPSHOT")
}

// 可选：按包名前缀过滤分析范围
level {
    include("com.example.core")
    exclude("com.example.generated")
}
```

> [!TIP]
> 若需要在 `build.gradle.kts` 中以无字符串形式精细控制单条规则（如 `enable(SafetyRules.noDivByZero, Severity.WARNING)`），可将规则包依赖放入 `buildSrc` 以共享 `RuleRef` 类型，完整写法见 [LevelGradlePluginTest.kt](level-gradle-plugin/src/test/kotlin/com/zxhhyj/level/gradle/LevelGradlePluginTest.kt) 与 [LevelExtension.kt](level-gradle-plugin/src/main/kotlin/com/zxhhyj/level/gradle/LevelExtension.kt)。

---

## 官方规则包

每条官方规则均为独立制品，需通过 `levelRule(...)` 显式引入，默认级别均为 `ERROR`：

| 制品坐标（`com.zxhhyj:*`） | 能力说明 | 源码 |
| :--- | :--- | :--- |
| `level-rule-no-swallow-cancellation` | 禁止在 `suspend` 函数/Lambda 中用 `catch` 或 `runCatching` 吞掉 `CancellationException` | [NoSwallowCancellationRule.kt](rules/level-rule-no-swallow-cancellation/src/main/kotlin/com/zxhhyj/level/rules/coroutines/NoSwallowCancellationRule.kt) |
| `level-rule-no-global-scope` | 禁止使用 `GlobalScope.launch` / `GlobalScope.async` | [NoGlobalScopeRule.kt](rules/level-rule-no-global-scope/src/main/kotlin/com/zxhhyj/level/rules/coroutines/NoGlobalScopeRule.kt) |
| `level-rule-non-cancellable-cleanup` | 限制 `withContext(NonCancellable)` 仅用于 `finally` / `catch` 内的挂起清理 | [NonCancellableCleanupRule.kt](rules/level-rule-non-cancellable-cleanup/src/main/kotlin/com/zxhhyj/level/rules/coroutines/NonCancellableCleanupRule.kt) |
| `level-rule-no-catch-throwable` | 禁止吞掉 `Throwable`（允许清理后重抛，避免吞掉 `Error`） | [NoCatchThrowableRule.kt](rules/level-rule-no-catch-throwable/src/main/kotlin/com/zxhhyj/level/rules/safety/NoCatchThrowableRule.kt) |
| `level-rule-no-div-by-zero` | 整型除零 / 模零检查（仅在存在具体反例时报错） | [NoDivByZeroRule.kt](rules/level-rule-no-div-by-zero/src/main/kotlin/com/zxhhyj/level/rules/safety/NoDivByZeroRule.kt) |
| `level-rule-require-and-check` | 静态校验 `check(...)` 及被调函数头部的 `require(...)` 前置条件 | [RequireAndCheckRule.kt](rules/level-rule-require-and-check/src/main/kotlin/com/zxhhyj/level/rules/safety/RequireAndCheckRule.kt) |
| `level-rule-contracts` | 校验 `invariant { ... }` 循环不变量归纳与 `ensures { ... }` 后置条件 | [ContractsRule.kt](rules/level-rule-contracts/src/main/kotlin/com/zxhhyj/level/rules/contracts/ContractsRule.kt) |

---

## 自定义规则

### 工作原理

`level` 自身不带任何规则，自定义规则通过 **Kotlin K2 编译器插件 + `ServiceLoader` SPI** 在编译期自动生效：

1. 业务模块通过 `levelRule(...)` 声明规则依赖，`level-gradle-plugin` 会把这些 JAR 放进 Kotlin 编译器的插件类路径。
2. 编译开始时，`level-core` 通过 `ServiceLoader` 扫描所有 `com.zxhhyj.level.api.LevelRuleProvider` 实现，自动加载其中的规则（默认按每条规则的 `defaultSeverity` 启用）。
3. 编译器遍历模块内每个函数的 **K2 IR**，分别交给三类引擎执行，违规直接输出编译器报错或警告：
   - **`flowRule`（控制流 / 路径分析）**：按函数特征过滤（`where`），监听方法调用（`onCall` / `onCallAllOverloads`）与异常捕获（`onTryCatch`），可借助 `pathFlag` 追踪分支状态或检查所有退出路径（`forAllExitPaths`）。
   - **`symbolicRule`（符号执行 / SMT 证明）**：监听四则/取模运算（`onDivOrRem`）、`check(...)`（`onStdlibCheck`）、被调方 `require(...)`（`onCalleePrecondition`）、`invariant`（`onLoopInvariant`）和 `ensures`（`onPostcondition`），调用 `prove(goal = ...)` 由内置求解器或 Z3 验证，找不到证明或发现反例时报错。
   - **`theorem`（CIC 定理证明）**：针对纯函数目标（`target`）声明前置/后置性质（`goal`），通过 `proof { induction / rewrite / omega ... }` 策略在编译期完成归纳证明。

### 从零编写一个规则模块（4 步）

**1. 新建 JVM 规则模块（`my-rules/build.gradle.kts`）**

```kotlin
plugins {
    kotlin("jvm")
}

dependencies {
    implementation("com.zxhhyj:level-api:0.1.0-SNAPSHOT")
}
```

**2. 编写规则包与 `Provider`（`my-rules/src/main/kotlin/com/example/rules/NoSystemExitRule.kt`）**

下面写一条最简单的规则——**禁止调用 `System.exit(...)`**。继承 `LevelRulePack()` 并用 `by flowRule` 定义规则，再提供一个无参公开的 `LevelRuleSetProvider` 供 `ServiceLoader` 加载：

```kotlin
package com.example.rules

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.Severity

object NoSystemExitRule : LevelRulePack() {
    // 委托属性名会自动生成规则 ID：com.example.rules.NoSystemExitRule.noSystemExit
    val noSystemExit by flowRule(defaultSeverity = Severity.ERROR) {
        // 每当函数体内调用了 System.exit(...)，就在调用位置报一条编译错误
        onCall(System::exit) { call ->
            report(
                at = call.element,
                message = "Do not call System.exit() directly."
            )
        }
    }
}

// 必须提供无参公开类，作为 ServiceLoader 入口暴露规则包
class NoSystemExitRuleProvider : LevelRuleSetProvider(NoSystemExitRule)
```

> 也可以加上 `where { fn.isSuspend }`（只检查协程函数）或 `pathFlag`（记录路径上是否先调用过前置校验），详见 [NoSwallowCancellationRule.kt](rules/level-rule-no-swallow-cancellation/src/main/kotlin/com/zxhhyj/level/rules/coroutines/NoSwallowCancellationRule.kt) 与 [SampleRules.kt](level-rules-sample/src/main/kotlin/com/zxhhyj/level/samples/SampleRules.kt)。

**3. 注册 SPI（`my-rules/src/main/resources/META-INF/services/com.zxhhyj.level.api.LevelRuleProvider`）**

```text
com.example.rules.NoSystemExitRuleProvider
```

**4. 在业务模块中挂载**

```kotlin
dependencies {
    levelRule(project(":my-rules"))
}
```

### 进阶：理解 `symbolicRule`（以 `NoDivByZeroRule` 为例）

像 [NoDivByZeroRule.kt](rules/level-rule-no-div-by-zero/src/main/kotlin/com/zxhhyj/level/rules/safety/NoDivByZeroRule.kt) 这类符号规则不是直接报错，而是把“**需要满足的数学条件**”交给 SMT 求解器验证：

```kotlin
object NoDivByZeroRule : LevelRulePack() {
    val noDivByZero by symbolicRule(defaultSeverity = Severity.ERROR) {
        reportUnknown(false)

        onDivOrRem { event ->
            prove(
                goal = event.divisor neq 0L,
                at = event.element,
                message = "Divisor '${event.divisor.toPrettyString()}' may be zero",
                kind = if (event.isRemainder) "ModByZero" else "DivByZero"
            )
        }
    }
}
```

编译期执行到 `a / b` 或 `a % b` 时，`prove(...)` 会结合当前路径上的 `if`、`require(...)` 等已知条件去求解 `b != 0`，结果有三种：
- **`Proved`（证明恒成立）**：例如前面写过 `require(b != 0)` 或 `if (b > 0)`，直接静默放行。
- **`Disproved`（找到反例）**：例如 `b` 没有任何非零约束，求解器构造出反例 `b = 0`，直接按 `ERROR` 报错并输出反例。
- **`Unknown`（无法证明也无法证伪）**：比如涉及复杂非线性运算或外部函数返回值；这里设了 `reportUnknown(false)`，表示“拿不准时不报警告”，避免误报。

### 更多示例源码

- 协程控制流规则（`flowRule` + `onTryCatch` + `forAllExitPaths`）：[NoSwallowCancellationRule.kt](rules/level-rule-no-swallow-cancellation/src/main/kotlin/com/zxhhyj/level/rules/coroutines/NoSwallowCancellationRule.kt)
- 路径状态追踪 / 符号规则 / 定理证明全集：[SampleRules.kt](level-rules-sample/src/main/kotlin/com/zxhhyj/level/samples/SampleRules.kt)
- 编译期验证示例应用：[VerifiedService.kt](sample-app/src/main/kotlin/sample/VerifiedService.kt) / [ClaudesCycles.kt](sample-app/src/main/kotlin/sample/ClaudesCycles.kt)

## 许可证

基于 [MIT License](LICENSE) 开源。

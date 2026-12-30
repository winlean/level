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

版本从 https://winlean.github.io/level 获取（Kotlin `2.4.21` / JDK 17+）：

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

**2. 引入 level 插件与规则包，手动启用规则（`build.gradle.kts`）**

适用于 JVM 与 KMP 工程（`id("com.zxhhyj.level")` 会自动接入 `commonMain` 及所有激活的 JVM / JS / Wasm / Native 编译目标）。

规则包是普通 Maven 制品，通过 `levelImplementation` 配置导入（KMP 项目同样适用，不会参与各目标编译解析）。导入不等于启用：只有 `level { rules { ... } }` 中显式启用的规则才会运行，未启用规则所属的规则包不会进入编译器 classpath。

```kotlin
plugins {
    kotlin("multiplatform") // 或 kotlin("jvm")
    id("com.zxhhyj.level") version "0.1.0-alpha.1"
}

dependencies {
    // 导入规则包；版本跟随 level
    levelImplementation("com.zxhhyj:level-rule-no-swallow-cancellation:0.1.0-alpha.1")
}

kotlin {
    jvm()
    // iosArm64(), js(), wasmJs(), linuxX64() ...

    sourceSets {
        commonMain.dependencies {
            // 可选：仅当代码中使用 invariant / ensures / forAll 契约原语时需要
            implementation("com.zxhhyj:level-api:0.1.0-alpha.1")
        }
    }
}

level {
    // 只列出要启用的规则；规则 ID = 规则包类全名 + 属性名
    rules {
        enable("com.zxhhyj.level.rules.coroutines.NoSwallowCancellationRule.noSwallowCancellation")
    }

    // 可选：按包名前缀过滤分析范围
    include("com.example.core")
    exclude("com.example.generated")
    // 可选：要求当前 Kotlin 库模块启用严格 explicitApi()，未启用或仅 warning 模式时构建失败
    requireExplicitApi.set(true)
}
```

`requireExplicitApi` 用于替代“库模块必须开启显式 API”的文本约定：在 `afterEvaluate` 阶段校验 `kotlin { explicitApi() }`，避免模式被降级为 warning 或遗漏。

规则启用入口（`enable` / `error` / `warn` / `disable` 均同时支持规则 ID 字符串和 `RuleRef`）：

- `enable("规则 ID")` / `enable(ruleRef)`：按默认级别启用（字符串形式默认 `ERROR`）；
- `error(...)` / `warn(...)`：以 ERROR / WARN 级别启用；
- `disable(...)`：关闭；
- `rule("规则 ID", severity)` / `rule(ruleRef, severity)`：显式指定级别。

> 启用未导入规则包的规则会直接报错；已导入但未启用的规则不会运行。

---

## 官方规则包

每条官方规则包均为独立制品，需通过 `levelImplementation(...)` 导入，并在 `level { rules { ... } }` 中按规则 ID 手动启用，默认级别均为 `ERROR`：

| 制品坐标（`com.zxhhyj:*`） | 规则 ID | 能力说明 | 源码 |
| :--- | :--- | :--- | :--- |
| `level-rule-no-swallow-cancellation` | `com.zxhhyj.level.rules.coroutines.NoSwallowCancellationRule.noSwallowCancellation` | 禁止在 `suspend` 函数/Lambda 中用 `catch` 或 `runCatching` 吞掉 `CancellationException` | [NoSwallowCancellationRule.kt](rules/level-rule-no-swallow-cancellation/src/main/kotlin/com/zxhhyj/level/rules/coroutines/NoSwallowCancellationRule.kt) |
| `level-rule-no-global-scope` | `com.zxhhyj.level.rules.coroutines.NoGlobalScopeRule.noGlobalScope` | 禁止使用 `GlobalScope.launch` / `GlobalScope.async` | [NoGlobalScopeRule.kt](rules/level-rule-no-global-scope/src/main/kotlin/com/zxhhyj/level/rules/coroutines/NoGlobalScopeRule.kt) |
| `level-rule-non-cancellable-cleanup` | `com.zxhhyj.level.rules.coroutines.NonCancellableCleanupRule.nonCancellableCleanup` | 限制 `withContext(NonCancellable)` 仅用于 `finally` / `catch` 内的挂起清理 | [NonCancellableCleanupRule.kt](rules/level-rule-non-cancellable-cleanup/src/main/kotlin/com/zxhhyj/level/rules/coroutines/NonCancellableCleanupRule.kt) |
| `level-rule-no-catch-throwable` | `com.zxhhyj.level.rules.safety.NoCatchThrowableRule.noCatchThrowable` | 禁止吞掉 `Throwable`（允许清理后重抛，避免吞掉 `Error`） | [NoCatchThrowableRule.kt](rules/level-rule-no-catch-throwable/src/main/kotlin/com/zxhhyj/level/rules/safety/NoCatchThrowableRule.kt) |
| `level-rule-no-div-by-zero` | `com.zxhhyj.level.rules.safety.NoDivByZeroRule.noDivByZero` | 整型除零 / 模零检查（仅在存在具体反例时报错） | [NoDivByZeroRule.kt](rules/level-rule-no-div-by-zero/src/main/kotlin/com/zxhhyj/level/rules/safety/NoDivByZeroRule.kt) |
| `level-rule-require-and-check` | `com.zxhhyj.level.rules.safety.RequireAndCheckRule.requireAndCheck` | 静态校验 `check(...)` 及被调函数头部的 `require(...)` 前置条件 | [RequireAndCheckRule.kt](rules/level-rule-require-and-check/src/main/kotlin/com/zxhhyj/level/rules/safety/RequireAndCheckRule.kt) |
| `level-rule-contracts` | `com.zxhhyj.level.rules.contracts.ContractsRule.loopAndPostcondition` | 校验 `invariant { ... }` 循环不变量归纳与 `ensures { ... }` 后置条件 | [ContractsRule.kt](rules/level-rule-contracts/src/main/kotlin/com/zxhhyj/level/rules/contracts/ContractsRule.kt) |

## 自定义规则

### 工作原理

`level` 自身不带任何规则，自定义规则通过 **Kotlin K2 编译器插件 + `ServiceLoader` SPI** 在编译期自动生效：

1. 业务模块在 `dependencies { levelImplementation(...) }` 中导入规则包制品；导入只是把规则包提供给 level，不会启用任何规则。
2. 在 `level { rules { ... } }` 中按规则 ID 显式启用后，level 才会把该规则所属规则包的 JAR 加入 Kotlin 编译器的插件类路径；未启用规则所属的规则包不加载。
3. 编译开始时，`level-core` 通过 `ServiceLoader` 扫描已加载规则包中的 `com.zxhhyj.level.api.LevelRuleProvider` 实现，并且只运行显式启用的规则（未启用的规则即使已加载也保持关闭）。
4. 编译器遍历模块内每个函数的 **K2 IR**，分别交给三类引擎执行，违规直接输出编译器报错或警告：
   - **`flowRule`（控制流 / 路径分析）**：按函数特征过滤（`where`），监听方法调用（`onCall` / `onCallAllOverloads`）与异常捕获（`onTryCatch`），可借助 `pathFlag` 追踪分支状态或检查所有退出路径（`forAllExitPaths`）。
   - **`symbolicRule`（符号执行 / SMT 证明）**：监听四则/取模运算（`onDivOrRem`）、`check(...)`（`onStdlibCheck`）、被调方 `require(...)`（`onCalleePrecondition`）、`invariant`（`onLoopInvariant`）和 `ensures`（`onPostcondition`），调用 `prove(goal = ...)` 由内置求解器或 Z3 验证，找不到证明或发现反例时报错。
   - **`theorem`（CIC 定理证明）**：针对纯函数目标（`target`）声明前置/后置性质（`goal`），通过 `proof { induction / rewrite / omega ... }` 策略在编译期完成归纳证明。

### 从零编写一个规则模块（4 步）

**1. 新建 JVM 规则模块（`my-rules/build.gradle.kts`）**

```kotlin
plugins {
    kotlin("jvm")
    `maven-publish`
}

dependencies {
    implementation("com.zxhhyj:level-api:0.1.0-alpha.1")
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

**4. 在业务模块中导入并启用**

```kotlin
plugins {
    id("com.zxhhyj.level") version "0.1.0-alpha.1"
}

dependencies {
    levelImplementation(project(":my-rules"))
}

level {
    rules {
        // 规则 ID = com.example.rules.NoSystemExitRule.noSystemExit
        enable("com.example.rules.NoSystemExitRule.noSystemExit")
    }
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
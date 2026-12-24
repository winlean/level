# Level

**Level** 是一个可扩展的 Kotlin K2 编译期能力内核（`com.zxhhyj:level-*`）：内核只提供控制流、符号执行、SMT 数学证明与符号匹配能力，不包含硬编码规则；所有规则通过外部无字符串 DSL 扩展包编写并挂载。

仓库地址：https://github.com/WY7XY/level

## 模块

- `level-api`：规则编写能力 API 与无字符串 DSL（`LevelRulePack`、`flowRule`、`symbolicRule`、`CallableRef`、`TypeRef`）
- `level-core`：Kotlin K2 编译器插件内核（`LevelCompilerPluginRegistrar`、`FlowAnalyzer`、`SymbolicAnalyzer`、`SmtSolver`）
- `level-gradle-plugin`：Gradle 插件（`id("com.zxhhyj.level")`，提供 `levelRule(...)` 与 `level { ... }` DSL）
- `level-rules-sample`：外部规则包示例（含 `CoroutineRules.noSwallowCancellation`、`SafetyRules`、`BusinessFlowRules`）
- `sample-app`：启用 `level` 进行编译期验证的示例模块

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

## 验证命令

```bash
./gradlew check
```

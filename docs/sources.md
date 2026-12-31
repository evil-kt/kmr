# 按需引入 KMR 公共源码

下游将选中的 Kotlin 文件放进自己的公共源码集。平台源码集提供同包的 `actual`。使用官方 KMP 时，两者放在同一个 KMP 模块中。自建前端可以直接传入逻辑路径和源码，不要求下游采用 KMR 的目录结构。

## 生成源码包

```sh
./gradlew kmrSourcesZip
```

在 `build/distributions/` 得到 `kmr-sources-<版本>.zip` 和同名的 `.zip.sha256`。默认版本来自 [gradle.properties](../gradle.properties)，可用 `-PkmrVersion=0.1.0-dev.1` 同时指定源码包和 JVM 构件的版本。普通 `build` 也生成源码包。生成过程只写入本地构建目录。

ZIP 根目录包含 Apache 2.0 许可证、`kmr-sources.json` 和各单元的源码。清单 `format` 为 1，`version` 为构建版本。对每个选中的名称，递归读取 `fragments[名称].requires`，同一依赖只加入一次。取 `root` 目录下的全部 `.kt` 文件，保留目录前缀作为逻辑路径。归档只分发公共声明和实现，不附带平台实现、编译器、IDE 插件或测试。

发布时从确定的提交生成归档，下游锁定版本和 SHA-256。混合使用不同提交产生的 JVM 桥接库和已编译调用方可能导致方法链接失败。升级时一起重编。现有 JVM 工程仍可使用 `:type`、`:compiler`、`:compiler:k2`、`:compiler:jvm` 和 `:ide`。一个编译单元内避免把同一份声明同时从 JAR 和源码引入。

## 选择能力

[构建脚本](../build.gradle.kts) 中的 `fragments` 表同时决定源码归档和 JVM 库使用的源目录。每个目录下的公共 Kotlin 文件位于 `src/commonMain/kotlin`。

| 名称 | 目录 | 直接依赖 | 内容 |
| --- | --- | --- | --- |
| `type` | type | 无 | 类型、声明、符号、作用域、推断、重载决议 |
| `model` | compiler/model | type | 源码、位置、诊断、绑定标识、属性、导入、IR |
| `analysis` | compiler/analysis | model | 前端、外部绑定、函数依赖与实际声明匹配 |
| `content` | compiler/content | 无 | 内容参数和槽位绑定 |
| `expression` | compiler/expression | type | 表达式查询 |
| `flow` | compiler/flow | 无 | 值来源追踪与调用图 |
| `lookup` | compiler/lookup | 无 | 名称和反向查找索引 |
| `incremental` | compiler/incremental | model、lookup | 增量失效规划 |
| `symbols` | compiler/symbols | model | 多声明、投影与符号引用快照 |
| `projection` | compiler/projection | model | 投影作用域 |
| `query` | ide/query | type | 补全与导航查询 |
| `editing` | ide/editing | symbols | 源码关联、重命名和编辑预览 |
| `sync` | platform/sync | 无 | 声明 `expect fun withMonitor` |
| `session` | compiler/session | model、sync | 按访问顺序淘汰的投影查询缓存 |
| `publication` | compiler/publication | sync | 分析票据、草稿和有效产物的切换 |
| `workspace` | ide/workspace | publication | 多文档工作区和过期分析管理 |

例如，选择 `editing,projection` 会同时引入 `symbols,model,type`。这些代码无需提供任何 `actual`。选择 `workspace` 只会额外引入 `publication,sync`。选择 `session` 与 `workspace` 时，每个目标只需提供一份同步实现。

## 给下游工程提供 actual

只有依赖闭包包含 `sync` 时，才在平台源码中实现 [withMonitor](../platform/sync/src/commonMain/kotlin/dev/evilkt/kmr/compiler/Monitor.kt)。选择实现时看运行 KMR 的宿主。例如运行在 JVM 上的 Dart 编译器可以直接使用以下代码。

```kotlin
package dev.evilkt.kmr.compiler

actual fun <T> withMonitor(owner: Any, action: () -> T): T =
    synchronized(owner, action)
```

按 `owner` 对象身份互斥，同一线程可以重入。同步执行一次回调，正常返回结果，异常时释放锁后传播异常。`Workspace.begin` 可能嵌套调用 `remove`，因此使用不可重入的锁会死锁。仅当各实例的访问都在同一执行线程时，才可像 [JS 参考实现](../platform/sync/src/jsMain/kotlin/dev/evilkt/kmr/compiler/JsMonitor.kt) 一样直接执行回调。

## KMP 下游示例

[examples/sources](../examples/sources/build.gradle.kts) 是独立的 Gradle 工程。示例从清单解析依赖，用 Sync 同步选中的文件到 `examples/sources/build/kmr/commonMain/`，再通过 `commonMain.kotlin.srcDir` 引入。只有选中同步能力才会加载下游自己的 [JVM](../examples/sources/actual/jvm/Monitor.kt) 和 [JS](../examples/sources/actual/js/Monitor.kt) 目录。从 KMR 仓库根目录运行以下命令。

```sh
./gradlew kmrSourcesZip
./gradlew -p examples/sources -PkmrModules=editing,projection compileCommonMainKotlinMetadata compileKotlinJvm compileKotlinJs
./gradlew -p examples/sources -PkmrModules=session,workspace jvmTest compileKotlinJs
./gradlew -p examples/sources -PkmrModules=all compileCommonMainKotlinMetadata compileKotlinJvm compileKotlinJs
```

也可复制该示例，在自己的工程中传入 `-PkmrArchive=/path/to/kmr-sources.zip` 指向已校验的归档。只想提取源码时运行示例的 `extractKmrSources` 任务。该任务会清理目标目录中上次选择的多余文件，请将自有实现放在目标目录之外。

## 自建编译流程

已有 JVM 宿主可以使用 [kmrSources](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/SourceArchive.kt) 校验归档并选择传递依赖。下面的例子使用 KMR 的 JVM 参考前端检查下游实现。

```kotlin
val common = kmrSources(archive, pinnedSha256, listOf("publication"))
val platform = Source("host/Monitor.kt", hostImplementation)
val input = ModuleInput("tool", "jvm", common + platform)
val settings = K2LibrarySettings(commonSources = common.mapTo(mutableSetOf()) { it.path })
val result = K2Frontend(settings = settings).analyze(input, emptyList())
check(result.successful) { result.diagnostics }
```

公共源码与平台实现要分开标记。自定义目标还需要提供相应的标准库并检查目标支持的语言特性。K2、PSI、CLI 和 IntelliJ 适配器仍在宿主侧构建。更多细节见[组装前端](frontend.md)。

## 官方 K2 宿主

[原生 K2 源码包](../compiler/k2/README.md#由宿主直接编译)包含 JVM 专属代码，由 `kmrK2SourcesZip` 生成。它与跨平台公共源码 ZIP 分开发布。只需要类型和查询的工程应继续按上文选择公共单元。

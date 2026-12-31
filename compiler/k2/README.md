# 在 KMR 中使用原生 K2

`:compiler` 只定义前端入口、查询和独立数据。`:compiler:k2` 依赖该模型，在编译时使用 K2，运行时由宿主提供同一版本的编译器。`:compiler:jvm` 实现默认的 Kotlin/JVM 分析流程。后端可以只选用其中的组件。

## 在标准前端中扩展 FIR

已有 `Platform.prepare` 可继续提供头文件和查询规则。需要影响 K2 实际推断时，从应用代码注册 [FirPlugin](src/main/kotlin/dev/evilkt/kmr/k2/FirExtensions.kt)。以返回类型取决于字符串实参的 `lookup` 为例，`Hooks` 的完整实现和回归用例见 [FirExtensionsTest](../jvm/src/test/kotlin/dev/evilkt/kmr/jvm/FirExtensionsTest.kt)。

```kotlin
class Books(private val key: String) : PlatformWithExtensions {
    override val id = "books"
    override fun prepare(input: ModuleInput) =
        Contribution(headers = listOf(Source("api.kt", "package api\nexternal fun lookup(key: String): Any")))

    override fun extensions(input: ModuleInput) =
        listOf(FirPlugin("books.literal", version = "1", configurationKey = key) { Hooks(key) })
}

val frontend = Frontend(Platforms(listOf(Books("title"))), K2Frontend())
```

- 工厂由可信宿主提供。工程文件没有指定插件 JAR 或执行任意程序的入口。重复 ID、空 ID、空版本或不支持的扩展会报错。
- 每次分析或重试创建独立注册器。`K2Frontend(K2Incremental(...))` 同时覆盖磁盘快照和常驻 FIR。缓存键包含 K2 版本和有序的 `id/version/configurationKey`。插件实现改变时更新版本，外部类型表或配置改变时更新配置键。只放稳定摘要，避免包含敏感配置。
- kDart 这类只需要头文件的平台仍可使用 `Platform.prepare`。按需传入增量上下文，独立完成 SDK 分析、后端检查和发布。类型与引用只在编译器当前阶段有效，后端失败时由应用保留上次成功产物。

## 使用平台自己的会话

已有解析流程可以在 FIR2IR 前直接调用 [FirSnapshots.capture](src/main/kotlin/dev/evilkt/kmr/k2/FirSnapshots.kt)，为需要导出的源码与头文件返回模块内唯一的逻辑路径，对目标标准库返回 `null`。`reused` 供另行合并旧文件事实的增量驱动使用，常规分析留空。

需要配合 `Frontend.analyze` 时，实现 [NativeCompiler<I>](src/main/kotlin/dev/evilkt/kmr/k2/NativeFrontend.kt)，用 `NativeFrontend(compiler, consume)` 装配。`I` 由应用指定，可以是原生 IR 和编译器上下文的组合。

1. 在创建原生会话前调用一次 `session.registrars()`，交给宿主自己的会话工厂。
2. 解析后、转换 IR 前调用 `session.capture(files) { ... }`。单次捕获可以保留出错文件中仍可用的引用与类型。
3. 用 `session.report(Diagnostic(...))` 交回前端和目标检查的诊断。附带可用的错误码与 UTF-16 半开区间。解析前的失败也可只报告诊断。
4. 通过目标检查后调用一次 `session.deliver(ir)`。消费者在本线程、宿主会话内同步执行。出现错误时禁止交付。仅查询且无消费者时可以跳过交付。

应用负责原生资源的创建、释放和后续生成工作。回调不得持有原生对象跨出作用域。返回、异常或取消均关闭本次交接，`FrontendResult` 只保留已抽取的数据。详见 [作用域测试](src/test/kotlin/dev/evilkt/kmr/k2/NativeFrontendTest.kt)。

## 为不同 K2 版本构建

默认 Gradle 构建使用仓库指定的 K2。外部宿主可以先在 KMR 根目录用 JDK 21 构建模型，再用自己的 JDK 和本地编译器目录编译桥接层。

```sh
./gradlew :type:jar :compiler:jar
python3 -B compiler/k2/build_for_host.py --lib "$K2_LIB" --out "$OUT/kmr-k2.jar"
```

脚本使用根目录 `gradle.properties` 中的 `kmrVersion` 选择同版模型 JAR。若构建模型时传了 `-PkmrVersion=...`，运行脚本时也传入相同的 `--kmr-version ...`。

`K2_LIB` 需要同一版本的 `kotlin-compiler-embeddable` 及其依赖。运行时放入 `type/build/libs` 和 `compiler/build/libs` 的模型 JAR、对应版本的 `kmr-k2.jar` 及宿主依赖。K2 原生 API 可能变化，不保证跨版本复用同一个桥接 JAR。

## 共享官方 K2 编译流程

[OfficialK2](src/main/kotlin/dev/evilkt/kmr/k2/OfficialK2.kt) 组织官方 Kotlin 编译器的解析、FIR 观察、平台检查和 IR 转换。JVM 参考实现和 [KlibCompiler](src/main/kotlin/dev/evilkt/kmr/k2/KlibCompiler.kt) 复用同一套顺序与错误检查。这条路径不需要引入独立的 Common Kotlin 编译器。

- JVM 宿主可用 `K2IrCompiler`，直接编译时 `input.bindings` 一同进入会话。原生调用方经 `NativeFrontend` 提供声明头和注册器。
- 采用 KLIB 转换规则的宿主用 `NativeFrontend(KlibCompiler { input, headers -> … }, consume)`。每次请求新建 `KlibTarget`，提供内建类型、符号命名、标准库、会话工厂和诊断策略。默认使用官方 LightTree。`KlibCompiler` 只进行内存转换，不写 KLIB。
- `K2Inputs` 区分用户文件、平台声明和目标标准库。`compilerPath` 可将逻辑名关联到调试路径。文件按给定顺序进入会话，文本来自同一份 `Source`。标准库不进入外部快照。
- `beforeIr` 观察用户 FIR。需要在 FIR2IR 后补做平台检查时设置 `PlatformChecks.AFTER_IR`。可恢复的类型错误仍能生成快照，检查失败时须报告至少一条错误。`prepare` 负责平台 IR 检查和交付对象构造。错误会阻止消费者运行。
- `K2Ir` 中的原生 IR、内建类型和源文件映射只能在同步回调内访问。结束时释放引用。`ParserEnvironment` 为需要额外语法扫描或 PSI 的宿主提供独立、延迟初始化的环境，宿主在不再使用时关闭。

### 由宿主直接编译

在 KMR 根目录运行 `./gradlew kmrK2SourcesZip`，将 `build/distributions/kmr-k2-sources-<版本>.zip` 与 SHA-256 一并交付。归档包含 `analysis` 的公共源码依赖闭包、当前模块的 JVM 原生 K2 代码、版本与许可。使用与宿主相同的官方编译器分别编译，避免在同一类路径混用该归档和已经包含这些类的框架 JAR。应用可以锁定归档独立构建，无须依赖相邻的 KMR 源码。

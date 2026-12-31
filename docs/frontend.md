# 组装前端

[Frontend](../compiler/analysis/src/commonMain/kotlin/dev/evilkt/kmr/compiler/Frontend.kt) 连接三个对象。宿主传入 `ModuleInput`，选中的 `Platform` 产生声明与扩展规则，`LanguageFrontend` 负责实际的语言分析。每次分析建立独立的 `TypeSystem`。平台 ID 在同一个注册表中必须唯一，当前支持 SPI 版本 1。

```kotlin
import dev.evilkt.kmr.compiler.Frontend
import dev.evilkt.kmr.jvm.*
import java.io.File

fun main() {
    val frontend = Frontend(installedPlatforms(), K2Frontend())
    val input = loadModule(File("examples/kjs/kmr.json"))
    val analysis = frontend.analyze(input)
    check(analysis.result.successful) { analysis.result.diagnostics }
    println(analysis.report().declarations)
}
```

纯 Kotlin 调用者可以用 `Platforms(listOf(myPlatform))` 显式注入，传入自己的 `LanguageFrontend` 和内存中的 `Source`。JVM 入口从指定类加载器使用 `ServiceLoader` 发现已安装实现。工程配置只能从已有 ID 中选取一个，不能指定要执行的程序、JAR 或插件类。

## 平台扩展在哪里生效

1. `Platform.prepare` 提供 `Contribution.headers`，让普通 Kotlin 声明参与名称解析、重载选择与推断。已有平台可以继续只实现这个接口。
2. 需要影响 K2 自身决策时，实现 `PlatformWithExtensions`，由受信任的宿主提供 [`FirPlugin` 工厂](../compiler/k2/README.md)。标准 `K2Frontend` 在全量、磁盘增量和复用内存 FIR 时都安装这些注册器。工程配置只能选择宿主已经装配的平台。
3. [FirSnapshots.capture](../compiler/k2/src/main/kotlin/dev/evilkt/kmr/k2/FirSnapshots.kt) 将选定文件的声明、泛型上界、表达式类型、引用与调用复制成独立数据。自建会话可以单独调用它，也可以通过 [NativeFrontend](../compiler/k2/src/main/kotlin/dev/evilkt/kmr/k2/NativeFrontend.kt) 传递诊断并同步消费目标 IR。位置为 UTF-16 半开区间，按实际交给编译器的源码计算。指向生成头文件的引用仍需平台映射回外部语言。
4. `Contribution.files/providers/relations/inference/names` 作用于抽取后的 KMR 查询。仅提供 `InferenceRule` 不会改变 K2 看到的返回类型。

## 分析公共源码集

[`K2CommonFrontend`](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/K2CommonFrontend.kt) 在 JVM 宿主中使用 Kotlin 的 K2 Metadata 前端。它一次分析整个公共模块，允许没有平台 `actual` 的 `expect` 声明。通过 `libraries` 显式传入公共依赖。该入口只产生可脱离 K2 会话的语义信息，目标后端负责提供缺失的平台实现。

宿主可以用 [`kotlinSources`](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/SourceArchive.kt) 读取给定根目录下的 Kotlin 文件。调用方提供固定的归档 SHA-256，加载器校验后按路径排序，保留原始文件路径、文本和 UTF-16 位置，拒绝重复路径和越界路径。

```kotlin
val sources = kotlinSources(archive, sha256, "commonMain")
val input = ModuleInput("shared", platformId, sources)
val frontend = K2CommonFrontend(libraries = commonDependencies)
val result = Frontend(platforms, frontend).analyze(input).result
check(result.successful) { result.diagnostics }
val bodies = result.functions.filter { it.signature != null && it.hasBody && !it.expected }
```

构建 Kotlin 标准库自身时，受信任的宿主可传入 `K2LibrarySettings(standardLibrary = true, optIns = ...)`，并按源码版本启用 `collectionLiterals` 和 `companionBlocks`。公共前端此时由源码定义内建类型。分析依赖 JVM 内建类型的局部库源码时可用 `K2Frontend(settings = ...)`。这些开关不会从工程配置自动开启。普通应用仍使用默认前端参数。公共模块目前全量分析，下面的增量会话适用于 JVM 前端。

## 函数签名和调用位置

通过内存中的 `FrontendResult` 可以读取 [函数与调用信息](../compiler/analysis/src/commonMain/kotlin/dev/evilkt/kmr/compiler/Frontend.kt)。它们与公开声明分开，平台后端不必根据函数名或源码文本推测结果类型。

- `functions` 记录有真实源码的函数、构造器和 Lambda 的位置、参数类型、推断的结果类型和挂起标记。返回可空值的多行 Lambda 仍保留可空结果。
- `calls` 按引用位置保留可定位的声明、可调用符号名、当前调用的结果类型、显式接收者类型和挂起标记。泛型调用可以指回原始声明，同时得到替换后的类型。类和方法各自拥有类型参数。私有泛型方法的类型参数也能由 `TypeParameter.owner` 找到源位置，方法不会因此进入公开作用域。
- `FunctionShape.signature` 和 `CallSite.signature` 对顶层函数使用声明处的重载键，可将二进制依赖的调用匹配到源码实现。键包含限定名、类型参数数目、扩展接收者和形参类型，泛型参数以位置表示。后端仍需处理私有函数的文件归属、冲突及平台类型映射。
- `FunctionShape.hasBody`、`expected`、`extensionReceiver` 和 `hasContract` 分别记录函数体、平台期望、扩展接收者和经 K2 解析的契约。调用的 `implicitReceiver` 区分隐式接收者与同名构造器，能穿过智能转换。
- `ProjectedType` 在替换时保留 `in`、`out` 方向。运行时表示由目标平台决定。参见 [LibrarySourceTest](../compiler/jvm/src/test/kotlin/dev/evilkt/kmr/jvm/LibrarySourceTest.kt)。
- `CallSite.typeArguments` 提供调用点经过推断的实参。例如对 `fun <T> pass(value: T): T` 调用 `pass("x")` 时，后端能直接取得 `String`。
- `expressionTypes` 用 `Span` 索引源码表达式的结果类型。稳定智能转换使用原表达式的位置，例如 `if (key is ValueKey<*>) key.value` 中第二个 `key` 指向 `ValueKey<*>`。`StarProjection` 保留星投影，由目标平台决定其表示。缺失、错误和合成表达式不保证有条目。
- `references` 可定位私有方法引用和主构造器的私有属性。增加位置不会把私有声明加入公开导出。CLI 的 JSON 报告继续使用原有的引用表，新增的函数和调用列表保留在内存中。

参见 [CallableSnapshotTest](../compiler/jvm/src/test/kotlin/dev/evilkt/kmr/jvm/CallableSnapshotTest.kt)。

### 按平台匹配 expect 和 actual

需要将公共模块接入平台实现时，将两组源码一起交给 `K2Frontend`，并在 `K2LibrarySettings.commonSources` 中给出公共片段的逻辑路径。K2 校验接收者、参数类型、可见性和返回值。KMR 还检查缺失的顶层函数重载，保留 `FunctionShape.actual` 标志和配对双方的声明位置。普通应用默认不开启该模式。

```kotlin
val options = K2LibrarySettings(commonSources = setOf("common/Clock.kt"))
val result = K2Frontend(settings = options).analyze(input, emptyList())
check(result.successful) { result.diagnostics }
val pairs = result.actualBindings()
```

[`expectSources`](../compiler/analysis/src/commonMain/kotlin/dev/evilkt/kmr/compiler/Actualization.kt) 可从已检查的源码集提取待匹配的函数声明。宿主提供每个文件包名和导入结束的偏移量。投影在内存中保留原有路径、行和 UTF-16 区间，匹配结束后可直接定位到原文件。投影不作为可执行实现。当前配对 API 处理有源码函数体的顶层 `actual fun`，尚未涵盖实际类型别名、类和属性。分片匹配需要全量分析。

### 按调用选择实现

[`functionDependencies()`](../compiler/analysis/src/commonMain/kotlin/dev/evilkt/kmr/compiler/DependencyClosure.kt) 按源码中的声明区间组织顶层函数的依赖。局部函数、Lambda 和函数引用归入所在的顶层实现。以区间为键可以区分不同文件的同名私有函数。应用与预编译库之间则通过 `signature` 匹配。JVM 宿主可在抽取签名时提供 `signatureAliases`，例如将 `java.util.Comparator` 对齐到 `kotlin.Comparator`，表达式类型仍来自当前平台。

```kotlin
val edges = analysis.result.functionDependencies()
val closure = dependencyClosure(entrySpans, edges.filterKeys { it !in platformImplementations })
val selected = closure.included
val platformRequirements = closure.external
```

`dependencyClosure` 也接受其他标识符和邻接表。遍历会消除重复并处理环。没有对应实现的键保留在 `external`，由宿主检查平台映射。该图只自动枚举当前模块可定位的顶层函数。类布局、内在操作和二进制依赖的识别属于目标后端。

[`availableSources`](../compiler/analysis/src/commonMain/kotlin/dev/evilkt/kmr/compiler/DependencyClosure.kt) 接收候选实现、依赖边和平台可提供的边界。它沿反向依赖排除无法闭合的调用方，保留依赖齐全的递归组。返回的 `blockedBy` 为每个被间接排除的节点保留一条直接原因。调用方可据此追踪缺失的类型、操作或平台实现。参见 [SourceSelectionTest](../compiler/src/test/kotlin/dev/evilkt/kmr/compiler/SourceSelectionTest.kt)。

### 实参顺序、默认值和变长参数

对有默认参数、`vararg` 或重排实参的函数，`CallSite.arguments` 会保留 K2 解析的 `ArgumentLayout`。它的 `slots` 按实参的源码顺序记录形参下标，不含接收者。空变长参数可能没有对应实参，同一变长参数中的多个实参共享下标。`varargIndex` 指向该形参，`elementType` 在 K2 给出元素类型时保留调用点的推断结果。通过 `omittedDefaults` 可以得到应补入的默认实参。普通顺序调用可以不携带这个记录。

后端应先按源顺序求值，遇到展开表达式时保留它在变长参数中的位置，最后在声明的作用域中按形参顺序求默认值。只按形参顺序求值会改变带副作用的具名调用。K2 的复合赋值保留选中的操作符，例如 `map += pair` 可直接定位到对应的 `plusAssign` 重载。

`FlexibleType` 保留平台类型的下界与上界，例如 `String!` 的两个边界分别是 `String` 与 `String?`。遇到捕获的类型参数，kmr 保留原位投影和绑定符号。对 `M : MutableMap<in K, V>` 调用 `getOrPut` 时，后端可以恢复键的类型参数而不丢失投影方向。这些事实与实参布局均存入增量快照。

### 内联与返回

`FunctionShape.inlineInfo` 和 `CallSite.inlineInfo` 记录内联函数的声明参数下标。类型实参中需要运行时可用的参数由 `reifiedParameters` 标记，值形参列表不计接收者。`FrontendResult.returns` 记录显式返回的源位置及 K2 解析的函数或 Lambda 目标，支持嵌套标签和非局部返回。内联调用边应使用 `DependencySite.INLINE`，这样修改函数体也会使传递调用方失效。

`DefinitelyNotNull` 保留 `T & Any` 对原类型参数的引用。替换和快照恢复会保留确定非空约束。`Intersection` 保留异构字面量和智能转换推断出的各个类型约束。公开签名可能已经被 K2 收宽，后端可分别读取函数返回类型与表达式的实际类型。上述信息和类型投影都会写入增量快照。

## 拆分后端声明与实现

[ModuleIr](../compiler/model/src/commonMain/kotlin/dev/evilkt/kmr/compiler/ModuleIr.kt) 给后端提供由 Kotlin 标准库实现的符号表。它和 `FrontendResult` 一起使用。平台自己选择签名与可执行树的具体类型，KMR 负责身份、归属、依赖和绑定顺序。

- `LinkName(module, namespace, owners, kind, name, discriminator)` 生成稳定的 `SymbolId`。命名空间可以是库或包。支持重载的后端可用规范化的接收者和参数类型作为 `discriminator`。源码位置、机器路径与遍历顺序都不参与身份。
- `ModuleIrBuilder.declare` 注册签名和归属，`implement` 单独绑定实现。抽象成员和类型别名可以只有签名。`origins` 单独保存 `Span`。位置变化可以和 API 变化分别比较。
- `reference` 分开记录签名和实现中的引用。模块内允许前向引用与循环，构造结束时检查悬空引用和重复定义。外部模块的解析交给目标平台。
- `ModuleIr.link` 先为所有声明分配符号，再向实现阶段传入已完成的符号表。需要进一步拆分类型与成员的后端也能分别读取 `declarations` 和 `bodies`。

kDart 将函数体、构造器初始化、委托和访问器存入实现表，把可供调用方使用的常量与默认值留在签名内。Dart 的规范名称、类层次、mixin 和二进制格式都在 kDart 中处理。使用增量模式时，kDart 通过通用依赖表决定哪些实现可以从上次成功的模块读取。

参见 [ModuleIrTest](../compiler/src/test/kotlin/dev/evilkt/kmr/compiler/ModuleIrTest.kt)。

## 增量编译

[通用的增量规划器](../compiler/incremental/src/commonMain/kotlin/dev/evilkt/kmr/compiler/Incremental.kt) 位于 `:compiler`，使用 Kotlin 标准库。后端负责提供能做结构相等比较的签名、实现和位置，或者预先计算它们的摘要。声明和实现沿用 `ModuleIr` 的符号身份与归属。

```kotlin
val plan = IncrementalPlanner.plan(
    previous = lastSuccessful,
    current = candidate,
    externalSignatures = changedApis,
    externalImplementations = changedInlineBodies
)
for (id in candidate.symbols.keys) {
    if (id in plan.reusable) restore(id) else generate(id)
}
```

`ModuleState` 的 `environment` 标识当前前端与目标环境，`sources` 是逻辑文件名到内容摘要的映射。`SymbolState` 分别保存文件、签名、实现、位置与所属声明。`SourceChanges.compare` 独立报告文件新增、删除和内容变化。对比新旧依赖图可以捕获已删除的声明和重新绑定的调用。失效原因在 `plan.invalidated`，按文件调度的后端也可以使用 `plan.recompile`。

| 依赖位置 | 失效规则 |
| --- | --- |
| `SIGNATURE` | 目标的签名变化时，使用方的签名也需要检查，继续向外传播。 |
| `IMPLEMENTATION` | 目标的签名变化时，重做使用方的实现。仅修改普通函数体时，调用者可复用。 |
| `INLINE` | 使用方的实现嵌入了目标实现，例如把属性初始化表达式放进构造器。目标实现发生变化也要传播。 |

父声明的签名变化会传到成员。初次构建或环境变化会让整个模块失效。平台还需要对查找范围变化做保守处理，例如新增同名声明可能影响之前没有指向它的调用。只有在验证并发布成功后才能把候选状态作为下一轮基准。

### K2/JVM 的文件级复用

[K2Incremental](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/K2Incremental.kt) 与 [SelectiveResolution](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/SelectiveResolution.kt) 位于 `:compiler:jvm`。把上一次成功的快照文件、独立的候选文件和环境标识传给 `K2Frontend(K2Incremental(previous, candidate, environment))`。宿主的环境标识需要覆盖工具链和平台输入。KMR 还会自动加入 K2 版本和有序的插件 ID、版本、配置键。插件实现和外部数据变动时应更新对应的版本或配置键。快照包含已脱离编译会话的类型、引用、属性、调用和诊断信息。它不保存可执行插件或 FIR 对象。

仅使用磁盘快照时，K2 仍需要为整个模块建立声明并推断类型。只有受影响的文件进入完整的 `BODY_RESOLVE` 和诊断。快照按源文件组织，跨文件引用按 UTF-16 偏移重定位。移动引用目标时，引用方的快照也会更新。损坏、版本不符或环境不同的快照不能作为复用依据。

### 常驻 K2 会话

编辑器或编译服务可以为同一个模块保留一个 [K2LiveSession](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/K2LiveSession.kt)。以下例子中的 `previous` 指向已发布快照，`candidate` 位于本次构建的临时目录。宿主负责在所有后端步骤成功后原子发布候选目录。

```kotlin
K2LiveSession().use { live ->
    for (request in requests) {
        val phase = K2Incremental(request.previous, request.candidate, request.environment, live)
        val result = K2Frontend(phase).analyze(request.input, request.headers)
        if (!result.successful) continue
        // phase.parsed 包含重新解析的 Kotlin 源文件和头文件。
        // phase.reusedFir 统计本轮直接用作符号来源的文件数。
        request.compileAndPublish(result)
    }
}
```

- 一个会话按顺序处理请求。默认同步写快照。传入 `Executor` 可以把快照写出和后端计算并行，宿主必须在发布前调用 `live.flush()` 并处理异常。下一次分析和关闭会话也会等待写入完成。
- 内存中只保留一份模块的 FIR 基准、其 K2 环境和上一次成功分析的独立事实。使用前核对磁盘快照摘要、输入清单、头文件和环境标识。每轮创建独立的源码符号提供器、作用域缓存和诊断收集器，复用基准中的标准库依赖。未改文件按 K2 原先的注册顺序提供声明。
- 与基准或上一次输入不同的文件需要重新解析。普通顶层函数签名变化时，按名字纳入可能的调用文件，包括别名和潜在重载。如果调用方自身的推断签名改变，继续扩大范围。已重新绑定的调用方不会意外退回旧声明。连续编辑不同文件时，重新解析的集合可能大于本次保存的集合。
- 新的引用边可能通过旧类型掩盖循环推断。遇到此类变化、复杂声明、类结构或导入变化时，回到完整模块解析。局部解析出现错误也会按全模块上下文再次检查。错误不会写入候选快照。
- `K2Frontend()` 仍运行标准全量流水线。这是单模块 Kotlin/JVM 参考实现，依赖 Kotlin 2.5.0 的 FIR API 和符号提供器构造顺序。升级 Kotlin 时需重新验证可见性、重载选择、推断和磁盘格式。

参见 [增量规划测试](../compiler/src/test/kotlin/dev/evilkt/kmr/compiler/IncrementalTest.kt) 和 [K2 差分测试](../compiler/jvm/src/test/kotlin/dev/evilkt/kmr/jvm/IncrementalFrontendTest.kt)。

## 委托属性和属性引用

`FrontendResult` 提供两组独立的源代码信息，CLI 报告也输出这两组数据。私有属性和局部属性保留位置与推断后的类型，不会因此出现在公开的成员补全里。

| 字段 | 消费方式 |
| --- | --- |
| `properties` | 用声明的 `origin` 定位属性。读取 `type`、`mutable`、`explicitGetter` 和可选的 `delegate`。委托记录原表达式区间、实际委托类型和 K2 选中的 `provideDelegate`、`getValue`、`setValue`。有源码的运算符附带目标区间 |
| `propertyReferences` | 用整个表达式的 `use` 查找 `::name`、`receiver::name` 或 `Type::name` 的目标、读写权限、值类型和调用时仍需提供的接收者。库声明可能没有可导航的源码位置 |
| `references` | 引用名称到声明的定位仍走通用引用表，可供编辑器使用 |

`KType.propertyReferenceType()` 识别已解析的 Kotlin 属性引用类型。外部访问带私有 setter 的属性时，引用可能只读。后端应按引用的 `writable` 生成接口。实例已绑定的引用与顶层属性引用均无需额外接收者，`Book::title` 仍需传入实例。

`libraryAccesses` 在前端内存结果中保留无本地声明位置的外部调用，包含完整名称和类型，后端可据此区分标准库与用户同名函数。K2 结束后，这些数据不持有 FIR 或 PSI 对象。状态存储、刷新、订阅和资源释放交给具体平台。

参考[属性数据结构](../compiler/model/src/commonMain/kotlin/dev/evilkt/kmr/compiler/Properties.kt)与[真实 K2 测试](../compiler/jvm/src/test/kotlin/dev/evilkt/kmr/jvm/PropertySnapshotTest.kt)。

## CLI

使用 JDK 21。运行 `./gradlew :compiler:jvm:installDist` 后，在仓库根目录执行。

```sh
CLI=compiler/jvm/build/install/kmr/bin/kmr
"$CLI" --platforms
"$CLI" examples/kgo/kmr.json
printf '%s' '{"Main.kt":"import dev.kjs.tables.twice\nfun total() = twice(false)"}' | "$CLI" --overlay examples/kjs/kmr.json
```

最后一条是故意传错参数的负例。标准输出为 JSON，含 `declarations`、`diagnostics` 和 `references`。退出码 0 表示通过，1 表示编译器报错，2 表示装配或输入失败。草稿通过标准输入传入，K2 在本次调用专用临时目录读取文件，结束时清理。原工程文件不会被改写。

```json
{
  "name": "shelf",
  "target": "kjs",
  "languageVersion": "2.4",
  "apiVersion": "2.4",
  "sources": ["Main.kt"],
  "bindings": ["hints.json"]
}
```

文件相对于配置所在目录，必须显式列出。语言与 API 级别可省略。一个配置描述一个模块，引用库默认只有 JVM 标准库和 JDK。这里只检查前端语义，平台专用运行时、链接和代码生成由下游提供。

## 内容参数和表达式

[ContentShape](../compiler/content/src/commonMain/kotlin/dev/evilkt/kmr/compiler/Content.kt) 保存平台解析出的单值、列表和回调参数。指定首选参数名后，平台可以据此生成直接内容块或具名作用域。绑定阶段保留调用次序并检查重复、未知与缺少的必填项。平台仍负责实际控件类型、父容器规则与目标代码。

[表达式工具](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/ContentExpressions.kt) 只拆分已解析的修饰符后缀。前端保留 Unit 内容块中末尾表达式的原始类型，`TypeSystem.findSupertype` 可以结合类型形参上界和实例化的父类型匹配平台声明。

## 从 Kotlin 导入外部符号

平台可以在请求外部库前用 [KotlinSourceSession](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/KotlinSourceSession.kt) 解析当前源码，再调用 [collectForeignUses](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/ForeignImports.kt)。传入平台拥有的包根集合，得到 [ForeignUses](../compiler/model/src/commonMain/kotlin/dev/evilkt/kmr/compiler/ForeignImports.kt)。结果包含文件级 import、别名和 UTF-16 位置，以及按名收集的成员、参数和父类型用法。它只描述语法需求，实际的符号、类型替换和可见性仍由外部解析器与 K2 确认。

`KtFile.importedClassifier` 为后端补足没有调用目标的静态限定符。它按显式导入、本包和唯一的通配候选查找，歧义保持未解析。kDart 用这一层区分不同库的同名类型，例如 Flutter 与 Web 各自的 Navigator。平台自己的 URI、包图和类型转换保留在平台实现内。

## 接入 kjs 和 kgo

本节是 JVM 参考宿主的适配样例。完整 Kotlin/Go 工具链通过 [KlibCompiler](../compiler/k2/README.md) 使用官方 K2 和自身的目标配置，单独注册平台，避免与同名示例冲突。

[内置平台](../compiler/jvm/src/main/kotlin/dev/evilkt/kmr/jvm/Platforms.kt) 接受预生成输入。两个示例的声明文件随仓库保存，常规测试无需启动 Node 或 Go。

| 来源 | 使用的输入与验证 | 现有边界 |
| --- | --- | --- |
| [kjs](../examples/kjs) | [导出脚本](../examples/kjs/export.mjs) 读取 `generate(..., {idea: true}).hints`，将 `hello` 和 `twice` 投影到原 Kotlin 包。验证显式别名、返回类型和错误实参 | 具名函数的 string、boolean、number、void 标量签名。暂不转换可选参数、rest、复杂 TS 类型或实现 JS 运行时 |
| [kgo](../examples/kgo) | 调用 `kgo -C <工程目录> kgobind`，消费 JSON 中的 `go/*.kt`。验证 `welcome` 的真实 Go 绑定和 Kotlin 调用 | 去掉示例中 JVM 无法识别的 GoName 和文件抑制标记。其他后端专有文件会被跳过。暂不处理指针、切片、完整 Go 标准库或值写回 |
| jvm | 业务 Kotlin 文件，可附加 Kotlin 声明文件 | 不读取项目的 Gradle 脚本 |

另有[独立复验脚本](../examples/verify_adapters.py)，在临时目录从 TS、Go 源码重新生成绑定并校验类型与引用。传入已构建且可信的两个仓库，kjs 需要 `npm run build:cli`，kgo 需要已完成 bootstrap。

```sh
python3 examples/verify_adapters.py --kjs /path/to/kjs --kgo /path/to/kgo
```

## 一个独立的 kDart 提供者

[实现](../compiler/dart-sample/src/main/kotlin/dev/evilkt/kmr/dart/DartPlatform.kt)只依赖 `:compiler`。在 [META-INF/services](../compiler/dart-sample/src/main/resources/META-INF/services/dev.evilkt.kmr.compiler.Platform) 中写入实现类全名，随 JAR 加载。默认 CLI 不包含 Dart，下面的命令通过额外的类路径接入。IDE 本地包的隔离工作进程也包含这个示例。

```sh
./gradlew :compiler:jvm:installDist :compiler:dart-sample:jar
java -cp 'compiler/jvm/build/install/kmr/lib/*:compiler/dart-sample/build/libs/*' dev.evilkt.kmr.jvm.MainKt --platforms
./gradlew -q :compiler:jvm:example
```

目前只接受每行一个 `external Type name(Type arg);`，如 [catalog.dart](../examples/kdart/catalog.dart)。示例将 Dart int 映射为 Kotlin Long，支持基础类型和可空返回值。尚未接 Dart Analyzer、泛型、命名参数或代码生成。后续可用 Analyzer 产出的声明替换示例解析器，保留同一装配入口。

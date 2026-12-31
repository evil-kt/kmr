# 平台绑定、增量与 IDE

## 从一次分析获得绑定

[ExternalBindings.kt](../compiler/analysis/src/commonMain/kotlin/dev/evilkt/kmr/compiler/ExternalBindings.kt) 定义共享数据。`Platform.prepare` 可返回 `Contribution(headers, projections = provider)`。实现 `ProjectionProvider` 时，用 `result.forEachHeader(headers)` 访问源声明、所属类型与 FIR 给出的声明区间。应用自建 K2 会话时，可以在 `capture` 后、`deliver` 前调用 `session.project(provider, input, headers)`。原生消费者和后续查询拿到同一份 `result.external`。

| 数据 | 用法 |
| --- | --- |
| `ExternalId` | 目标、变体及 `LinkName`。名称空间使用包、库或模块的稳定身份。区分所属类型、成员种类和重载，避免用表达式类型和临时文件偏移充当身份 |
| `BindingId` | 同一原声明上的特定入口。Go 的普通、抛错、Result 三种调用各有一个入口 |
| `DeclarationOrigin` | 真实声明的拼写与可选 UTF-16 区间，和绑定头文件区间分别保存 |
| `ExternalBinding` | 入口、投影名称、头文件位置、来源、平台载荷和写入权限 |
| `BoundUse` | 当前调用或引用的入口和可选的表达式载荷。由 `ExternalSnapshot.link` 按 FIR 解析出的引用目标关联 |

`analysis.result.external.bindingAt(path, offset)` 只返回唯一匹配。位置按输入文档从 0 开始，结束位置不在区间内。来源缺失或有歧义时，不应猜测原始文件或执行编辑。

[载荷注册](../compiler/analysis/src/commonMain/kotlin/dev/evilkt/kmr/compiler/ExternalBindings.kt)只接受宿主显式提供的种类、版本和字段解码器。`K2Incremental` 的可选 `projections` 和 `payloads` 让磁盘和常驻分析保存同一份载荷。格式、解码器版本或环境变化时重建。有源码改动时重新关联位置。`TargetEnvironment` 包含变体、平台版本、目标标准库、能力、选项和外部契约。宿主要对没有反映在头文件中的环境变化更新相应摘要。

## 增量失效与发布

[IncrementalPlanner](../compiler/incremental/src/commonMain/kotlin/dev/evilkt/kmr/compiler/Incremental.kt) 允许平台提供 `ModuleState.lookups` 和 `candidates`。每次实际查找记录调用方、作用域、名称及依赖位置，包括未命中时的查找。候选集合变化和候选签名变化都会重新检查这些调用方，仅修改实现时沿内联边传播。K2 参考前端通过 `LookupTracker` 收集文件查找记录。编译器或插件没有提供完整记录时，保留保守的文本筛选和全量回退。

每个模块和环境单独持有一个 [Publications](../compiler/publication/src/commonMain/kotlin/dev/evilkt/kmr/compiler/Publications.kt)。`begin` 生成本次票据。`record` 接受草稿结果，只有有效结果可以成为可用声明。平台在独立目录生成、链接和验证，全部成功后调用 `publish` 在互斥区内切换已完成的产物。该回调应只做一次原子替换，平台负责临时文件回收。新的请求和取消会使旧票据失效。`current()` 分别提供草稿、声明和产物的版本。

## IntelliJ 工作区

同一目录可以并存 `kmr.json`、`kmr.go.json`、`kmr.web.json` 等清单。打开源文件并运行 **Tools → Analyze KMR Module**。若有多个匹配的清单，选择要使用的环境。下面的例子使用 kjs 生成的 TypeScript 成员表。

```json
{
  "name": "reader",
  "target": "kjs",
  "variant": "web",
  "sources": ["common/Book.kt", "web/App.kt"],
  "sourceRoots": ["common", "web"],
  "bindings": ["members.json"],
  "foreignSources": ["models.ts"],
  "analysisLibraries": []
}
```

- `sources` 是本次分析的完整 Kotlin 文件清单，支持未保存内容。`sourceRoots` 是要在 IDE 挂载的源码目录。`analysisLibraries` 只作为 IDE 模块的依赖根，不会被加入工作进程的执行类路径。路径均相对清单目录。
- `foreignSources` 明确列出可导航和改名的外部源码。导入时应保存外部文件和生成绑定。IDE 检查每份输入的修改戳，过期的结果不会取代新结果。交叉的源码集合切换环境，互不相干的模块可分别保留结果。
- 默认启动隔离的 `standard` 分析进程。`engine` 还可以选择 `kdart` 或 `kgo`，要求与 `target` 一致。由宿主环境指定已安装的编译器位置。kDart 使用 `KDART_HOME/build/install/kdart/lib`，kgo 使用 `KGO_HOME`、`KGO_JAVA_HOME` 和可选的 `KGO_USE_ENGINE`。普通 `kmr` CLI 继续使用自己的服务注册表。
- **Tools → Rename External Declaration** 从已解析的 Kotlin 使用点出发，预览当前模块已映射的声明和引用。在同一个写命令中变更多份文档，可以一次撤销。只处理可核实的标识符、显式导入和已知投影拼写。没有完整索引的外部调用者、动态属性、复杂解构和框架模板需交给平台自身的重构工具。修改外部 API 后重新生成绑定。
- IDE 生成的头文件位于 IDE 系统目录，正常命令行构建无需读取它们。插件只替换受管目录和自己添加的模块根。平台内的对象身份、写回、转换与发射仍由平台处理。

## 回归入口

```sh
./gradlew build :compiler:jvm:installDist
./gradlew -PideaHome="$IDEA" :ide:intellij:test :ide:intellij:buildPlugin :ide:intellij:probeJar
python3 -B ide/intellij/smoke.py "$IDEA" idea
```

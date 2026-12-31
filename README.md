# KMR · Kotlin MultiRuntime

KMR 是一个实验性的 Kotlin 编译器与 IDE 基础库。它为不同运行时的语言工具提供统一的声明、类型、作用域和引用查询。每次分析面向一个目标运行时。

项目包含 Kotlin K2 前端适配、外部语言绑定、增量分析和可选的 IntelliJ 插件。API 与配置格式仍可能变化。

## 快速体验

使用 JDK 21 构建并运行仓库内的示例。

```sh
./gradlew build :compiler:jvm:installDist
compiler/jvm/build/install/kmr/bin/kmr examples/kjs/kmr.json
```

官方 K2 宿主可通过[共享编译流程](compiler/k2/README.md#共享官方-k2-编译流程)注入平台会话、目标标准库和检查，复用解析至 IR 的流程。`./gradlew kmrK2SourcesZip` 可导出适合独立构建的宿主源码包。

## 按需引入源码

`./gradlew kmrSourcesZip` 在 `build/distributions/` 生成公共源码 ZIP 和 SHA-256 文件。下游按 [源码清单与接入说明](docs/sources.md) 选择能力。类型、调用流、查找索引、投影作用域和编辑预览可直接使用。选择缓存会话、发布管理或并发工作区时，由下游提供一个同步函数的 `actual`。

[独立 KMP 示例](examples/sources/build.gradle.kts) 只读取生成的 ZIP，可以分别试用无平台实现的组合和自带 JVM、JS 实现的组合。

```sh
./gradlew kmrSourcesZip
./gradlew -p examples/sources -PkmrModules=editing,projection compileKotlinJvm compileKotlinJs
./gradlew -p examples/sources -PkmrModules=session jvmTest compileKotlinJs
```

[Apache License 2.0](LICENSE)

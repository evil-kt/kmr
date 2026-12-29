# KMR · Kotlin MultiRuntime

KMR 是一个实验性的 Kotlin 编译器与 IDE 基础库。它为不同运行时的语言工具提供统一的声明、类型、作用域和引用查询。每次分析面向一个目标运行时。

项目包含 Kotlin K2 前端适配、外部语言绑定、增量分析和可选的 IntelliJ 插件。API 与配置格式仍可能变化。

## 快速体验

使用 JDK 21 构建并运行仓库内的示例。

```sh
./gradlew build :compiler:jvm:installDist
compiler/jvm/build/install/kmr/bin/kmr examples/kjs/kmr.json
```

[Apache License 2.0](LICENSE)

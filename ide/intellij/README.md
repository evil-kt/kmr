# KMR 的 IntelliJ 宿主

插件通过 `dev.evilkt.kmr.kotlinHost` 扩展点读取 Kotlin PSI。每个 IDE 进程只应有一个 Kotlin PSI 所有者。发现零个或多个提供者时，分析入口关闭。三个可选依赖分别登记同一接口的实现。

| 环境 | PSI 所有者 | 安装组合 |
| --- | --- | --- |
| IntelliJ IDEA、Android Studio | 官方 `org.jetbrains.kotlin` | 保留官方插件，安装 kmr.zip |
| Rider + KSharp | `dev.dotktr` | 保留 KSharp，安装 kmr.zip |
| Rider 独立实验 | `dev.evilkt.kotlin` | 干净的 Rider 配置中安装 evil-kt-local.zip 和 kmr.zip，关闭 KSharp、官方 Kotlin 插件 |

[独立宿主](src/evil/META-INF/plugin.xml)使用本地 KSharp 构建的 `fir.jar`，注册 Kotlin 文件类型、解析器、语法高亮、注释、括号匹配和折叠。该 ZIP 仅供本地验证。未迁移 KSharp 的 MSBuild、RD、ReSharper、编辑动作与 CLR 语义服务。使用者需自行提供受信任且匹配的 PSI 库，发布前还需核对依赖与许可。

## 官方 Kotlin 插件上的项目接入

KMR 0.5.0 提供三类通用能力。平台插件负责清单解析、外部声明、源码位置和预览协议。

- [KotlinWorkspace](src/main/kotlin/dev/evilkt/kmr/intellij/KotlinWorkspace.kt) 在工程的 `build/kmr-ide/<target>/` 中维护生成的 Kotlin 声明，加入应用源码根和独立的声明根。优先使用已有项目 JDK 与标准库。在没有项目 JDK 时可使用 IDE 已登记的 Java SDK，缺少已登记 SDK 时加入宿主运行时的 `java.base`。不全局注册新的 JDK。由官方插件在当前编辑器中解析类型、提供补全和检查草稿。
- [SourceOrigins](src/main/kotlin/dev/evilkt/kmr/intellij/SourceOrigins.kt) 接收平台提供的声明来源，先通过宿主解析现有 PSI 引用，再将生成声明的 UTF-16 位置映射到平台源码。反向调用只接受可核对的调用名和声明范围。映射失效时交回 IDE 正常导航。
- [PreviewPanel](src/main/kotlin/dev/evilkt/kmr/intellij/PreviewPanel.kt) 提供工具窗口画布、尺寸选择和会话管理。[PreviewInput](src/main/kotlin/dev/evilkt/kmr/intellij/PreviewInput.kt) 按画面实际缩放比例换算指针位置与双轴滚动量，在面板持有焦点时处理按键和输入法提交。失焦时释放按下的键和鼠标。后端负责渲染器和平台事件映射。面板只保留最近一帧等待绘制，停止或释放面板后忽略旧会话消息。

KMR 使用独立的插件 ID 和 `kmr.json` 清单。现有 kDart 插件仍依赖原来的 kCore 插件。

## 构建

在仓库根目录运行。默认构建不要求安装 IDE。传入 `ideaHome` 后会启用 `:ide:intellij`。

```sh
IDEA="$HOME/Applications/IntelliJ IDEA.app/Contents"
RIDER="$HOME/Applications/Rider.app/Contents"
KS="$HOME/RiderProjects/KSharp/KSharp/standalone/build"
./gradlew -PideaHome="$IDEA" :ide:intellij:buildPlugin :ide:intellij:probeJar
./gradlew -PideaHome="$IDEA" -PksharpFir="$KS/fir.jar" :ide:intellij:buildEvilKt
```

产物位于 `ide/intellij/build/distributions/`。选择 **Settings → Plugins → Install Plugin from Disk** 安装所需 ZIP。先使用独立配置验证。

## 单次分析 kmr.json

打开 [kjs 示例](../../examples/kjs) 下的 Main.kt，执行 **Tools → Analyze KMR Module**。插件按当前文件向上查找最近的 kmr.json，读取配置中列出的 Kotlin 文档。修改 `twice(21.0)` 为 `twice(false)`，保留未保存状态，重新运行操作查看 FIR 错误。工程配置和输入绑定文件需要保存。

- 宿主的 KtFile 只在当前 IDE 中读取。插件通过标准输入将文档副本传给独立 JVM，工作进程从 ZIP 的 frontend 目录加载 K2 和 Platform。宿主插件的 lib 目录不包含第二份 Kotlin 编译器。
- 显式运行后发布一份检查结果。文档、文件或版本发生变化时停止使用旧结果，需再次运行分析。当前服务每个项目保留最近一次模块结果。
- 诊断标记、跳转和补全使用已发布的快照。跳转仅限本模块可精确定位的源码引用。补全支持已解析的简单属性或无参函数返回值的成员，如 `selected().title`。宿主自己的检查和补全仍在运行。没有向官方 K2 会话注入目标平台声明。
- 一次检查新建一个 JVM，源文本会进入短期临时文件。没有自动后台编译或在当前项目执行外部生成器。

## 隔离验证

[smoke.py](smoke.py) 使用 macOS IDE 自带的 JBR，创建隔离配置与插件目录。测试驱动只进临时沙箱，产品包不带测试入口。Rider 需要有效本地授权，按 KSharp 测试方式可用环境变量指定已有的本机配置目录。脚本只在临时配置中建立链接。

```sh
python3 ide/intellij/smoke.py "$IDEA" idea
python3 ide/intellij/smoke.py "$HOME/Applications/Android Studio.app/Contents" studio
export KMR_RIDER_PROFILE="$HOME/Library/Application Support/JetBrains/Rider2026.2"
python3 ide/intellij/smoke.py "$RIDER" ksharp "$KS/distributions/KSharp-0.5.0-alpha.8.zip"
python3 ide/intellij/smoke.py "$RIDER" evil
```

检查 Kotlin 文件归属、词法高亮、操作和扩展注册、内存草稿推断、引用及成员结果、过期提交与文档变更。采用无界面进程，没有测量键入到弹窗的时间，也未验证完整 GUI 工作流。

## Kotlin/Go 原生分析

在应用的 `go.mod` 旁使用 `kmr.go.json`，将 `target` 和 `engine` 均设为 `kgo`。`sources` 登记 Kotlin 源，`foreignSources` 登记 Go 源。仍可识别 `engine=kgo` 的旧 `kcore.json` 和 `kcore.go.json`。保存清单后，运行 **Analyze KMR Module**。Go 工作进程取得当前模块的声明，不需要手动写入 `kgobind.json`。

设置 `KGO_HOME`、`KGO_JAVA_HOME` 和可选的 `KGO_USE_ENGINE`。新引擎包含 `kmr-k2.jar`，插件只加载该引擎及 `build/kmr/<版本>/worker`。不含此 JAR 的旧安装保留旧进程入口。开启 `KMR_SMOKE_KGO=1` 运行 `smoke.py` 可额外验证未保存的 Kotlin 和 Go 文档、跳转来源和重命名预览失效。

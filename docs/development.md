# 开发指南

本地构建、测试、真机调试，以及往这个仓库里加代码时要遵守的约定。架构和各包职责先看 [architecture.md](architecture.md)。

## 环境

| 项 | 要求 |
| --- | --- |
| JDK | 运行 `gradlew` 需要本机有 JDK。Gradle 守护进程使用的 JDK 版本写在 `gradle/gradle-daemon-jvm.properties`，本机没有时会经 foojay 自动下载 |
| Android SDK | 编译用的 SDK 版本写在 `app/build.gradle.kts` 的 `compileSdk`，缺平台时 AGP 会自动安装（需要已接受许可证） |
| AGP / Kotlin | 版本统一在 `gradle/libs.versions.toml` |
| 设备 | arm64；最低系统版本是 `app/build.gradle.kts` 的 `minSdk`；APK 只带 arm64 的 proot |

`local.properties` 里写 `sdk.dir`，不进仓库。需要代理时把 `systemProp.http(s).proxyHost/Port` 写进自己的 `~/.gradle/gradle.properties`，不要写进仓库的 `gradle.properties`（CI 和别人的机器没有这个代理）。

## 构建与测试

```bash
./gradlew assembleDebug
```

```bash
./gradlew testDebugUnitTest
```

Windows PowerShell 用 `.\gradlew.bat`。`./gradlew check` 还会跑 `checkUtf8Encoding`，检查所有文本文件都是 UTF-8。

在 Git Bash 里 `./gradlew` 可能把 `JAVA_HOME` 转成 `/cygdrive/...` 后找不到 java。遇到时直接用 JDK 跑 wrapper：

```bash
"$JAVA_HOME/bin/java" -classpath gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain assembleDebug
```

产物在 `app/build/outputs/apk/debug/`。debug 包用每台机器自动生成的调试密钥签名，不同机器构建的包互相覆盖安装前要先卸载（卸载会清掉容器数据）。发布流程见 [contributing.md](contributing.md) 的“发布与签名”。

### 单元测试覆盖了什么

只有 JVM 单元测试（`app/src/test`），没有仪器测试。可测的纯逻辑都写成 `internal` 顶层函数或无 Android 依赖的类，方便直接测：

| 测试 | 覆盖 |
| --- | --- |
| `files/ContainerDocumentsTest` | 容器文件共享：documentId 与路径互转、拒绝越界 id、按容器语义解析符号链接（l2s 替身、绝对路径链接、链接成环）、MIME 推断、新建时避开重名 |
| `cleanup/StorageCleanupScriptsTest` | 清理空间：读出各类大小和被跳过的类、只删勾选的、装依赖/装软件或协议端安装期间跳过缓存、日志默认不勾 |
| `diagnostics/FailureCodesTest` | 错误码的格式和拼法、从 apt、uv、git、OkHttp 等输出认原因（规则顺序、只看尾部、MaiBot 运行时只认几类） |
| `diagnostics/LogRedactorTest` | 诊断信息打码：已知密钥原样替换、常见密钥格式、QQ 号和手机号、公网 IP（局域网和 DNS 地址保留）、不重复打码 |
| `diagnostics/DiagnosticReportTest` | 诊断报告排版、从日志里读最近的失败、复制内容只留最新的日志、诊断包、预填的 Issue 链接 |
| `diagnostics/TerminalLogFilesTest`、`diagnostics/CrashRecorderTest` | 终端输出落盘（时间戳、分文件、总量上限、读尾部、写不进去一分钟后自己接着写）、闪退记录（内容、只问一次、保留份数） |
| `maibot/MaiBotDependencyStepTest` | 依赖安装失败文案、从 uv 输出里提炼失败原因（换源重试过时只看最后一次） |
| `maibot/MaiBotScriptsTest` | 装依赖下载失败时换 PyPI 源并记住、不是下载问题时重建 `.venv`、所有 uv 命令都读记下的源 |
| `maibot/MaiBotStartupTest` | 等 WebUI 时的判断：就绪、反复退出、没拉起、端口被别的程序占着、超时 |
| `maibot/MaiBotAgreementTest` | 协议 hash 与 MaiBot 的算法一致（换行归一） |
| `maibot/MaiBotInstancesTest` | MaiBot 1.4.x 多实例发现与活跃实例选择（解析 `registry.sqlite3` 与 `bots/` 目录、兼容旧版单实例布局） |
| `maibot/PluginDirLookupTest` | 按清单 ID 找插件目录（插件市场副本、临时目录、保留目录） |
| `maibot/MaiBotProjectVersionTest` | 从 pyproject.toml 读 MaiBot 版本 |
| `maibot/PluginConfigTomlTest` | 判断配置值是否在一行内写完 |
| `maibot/update/MaiBotUpdateReportTest` | 在线更新脚本输出的解析 |
| `maibot/update/MaiBotUpdateScriptsTest` | 在线更新拉取前、确认没有 git 在跑时清掉残留的 git 锁；动源码前先记下目标提交，被打断后不联网接着做完 |
| `maibot/update/MaiBotAutoUpdateTest` | MaiDroid 更新后要不要自动升级 MaiBot：刚更新过才升级，同版本、降级、还在 OOBE、设置里关掉时不升级 |
| `maibot/update/MaiBotChannelTest` | MaiBot 更新通道：正式版（main）与测试版（dev）识别及切换判定 |
| `oobe/OobeSetupStateTest` | 安装卡片按顺序判断完成 |
| `oobe/OobeAutoRetryTest` | OOBE 失败后的自动重试：断网时等网络回来、其他网络错误隔一阵重试两次、重试解决不了的交给用户 |
| `pet/DesktopPetProtocolTest`、`pet/PetAssetResolverTest`、`pet/PetFlingPhysicsTest` | 悬浮桌宠 URL/Origin 校验、缩放夹紧与拖拽载荷、音频/媒体 HTTP `Range` 分段解析、屏幕滑行物理速度估算与撞墙果冻回弹模型 |
| `pet/AssistantConversationTest` | 系统助理单次截图授权、取消与会话回收、乱序收件确认、打断及回复去重 |
| `platform/qq/QqCustomSourceTest` | QQ 协议端自定义来源解析：校验 `.zip`/`.tar.gz`/`.tgz` 直链、`www.github.com` 归一化、仓库基础地址与锁定 tag |
| `platform/qq/SnowLumaAdapterConfigTest` | SnowLuma 适配器配置迁移与安装防锁：识别 MaiBot 生成的配置、按多实例目录安装并串行防并发踩锁、启用并连本机 OneBot、搬旧配置跳过多行值、MaiBot 版本门槛、OneBot token 共用 |
| `platform/napcat/NapCatQrCodeRefreshTest` | 二维码自动换码策略 |
| `platform/napcat/NapCatWebUiPageTest` | NapCat 管理页地址、扫码完成判断 |
| `platform/napcat/NapCatScriptsTest` | NapCat 安装与运行脚本：从自定义仓库/直链下载并用 `unzip -t` 校验、LinuxQQ 断点续传与 404 备源回退、修复失效 `unzip` 软链、`proot -b` 挂载 `qq-package.json`、只保留完整配置、Xvfb 自己挑空着的显示号 |
| `platform/snowluma/QqProcLocksSyncTest` | 宿主侧从 QQ 进程 `fdinfo` 提取锁记录并原子写入 `/proc/locks` 替身 |
| `platform/snowluma/SnowLumaScriptsTest` | SnowLuma 安装与运行脚本：从自定义源或锁定 tag 下载归档并校验 `tar -tzf`、LinuxQQ 断点续传与失败重试、从 `package.json` 提取真实版本、LinuxQQ 按固定 sha256 校验、OneBot 配置共用端口和 token、`wait -n` 保育与 Node 堆上限设置 |
| `platform/snowluma/SnowLumaWebUiTest`、`platform/snowluma/SnowLumaPlatformStateTest` | SnowLuma 管理页接口的进程列表解析、登录进度归类（多个 QQ 时已登录的优先）；已登录的判断、“已连接”卡片的登录提示 |
| `platform/snowluma/XwdScreenTest` | 解析 Xvfb 的屏幕文件：裁出 QQ 窗口、屏幕上还没窗口、文件写了一半或不是 XWD、画面变了才换签名 |
| `platform/qqofficial/QqOfficialPlatformTest` | MaiBot 内置 QQ 官方机器人适配器检测、`settings.py` 动态解析默认 `config_version`、多实例 `config.toml` 读写、连接报错及 `4914`/`4915`/`4009` 识别、状态文案 |
| `runtime/ContainerDnsTest` | 容器 resolv.conf 生成：系统 DNS 优先、过滤不可用地址 |
| `runtime/LoopbackHttpTest` | 回环主机地址判定（支持 IPv4/localhost/IPv6，供回环请求强制直连免代理） |
| `runtime/ContainerTimeZoneTest` | 容器时区跟随手机：容器有同名 zoneinfo 就用原名，没有就按当前偏移换成 Etc/GMT∓N，半点偏移退回 UTC，挡掉越出 zoneinfo 的时区名；改写 /etc/localtime 和 /etc/timezone |
| `runtime/GitHubMirrorsTest` | 宿主侧可用的下载线路、容器脚本里的镜像列表 |
| `runtime/AptMirrorsTest` | apt 换源：默认清华、都用 http、只在下载失败时换、容器 SSH 装 sshd 也用；下载 30 秒没动静算失败 |
| `runtime/MirrorConfigTest`、`runtime/MirrorManagerTest` | GitHub / APT / PyPI 三类镜像源配置解析、自定义地址规范化与自动测速/手动预设优先级切换 |
| `runtime/ProotCommandTest`、`runtime/ProotInteractiveShellTest` | PRoot 命令行组装、核簇排除脚本、附加挂载与本地交互式容器 bash 启动参数 |
| `runtime/DpkgStateTest` | dpkg 上次没做完的判断：updates 里有没并进 status 的记录、包停在解包或配置到一半 |
| `runtime/DurableFilesTest` | 原子写文件：整份替换、不留临时文件、写不成时旧内容不动；量已下载缓存的大小 |
| `runtime/NetworkStatusTest` | 没连网时给出 NET-OFFLINE，系统没验证过能上网照常放行 |
| `runtime/OwnChildProcessesTest` | 宿主机同 UID 子进程枚举、SIGKILL(137) 进程水位日志与先 TERM 后 KILL 挂起清理 |
| `runtime/RequestExitScriptTest` | 停止时在容器里通知谁退出：MaiBot 只通知 Runner、QQ 只通知主进程（用真机抓到的进程命令行验证），不会选中脚本自己；退出码的含义；清理残留时认得出 MaiBot 的每一层进程、不碰 NapCat |
| `service/LowBatteryPolicyTest` | 低电量（<5%）暂停与充电/高电量（≥10%）恢复的双阈值判定 |
| `service/SafeExitStateTest` | 安全退出进度：什么时候算全部停下、常驻通知显示哪一项 |
| `ssh/ContainerSshScriptsTest` | 容器 SSH 安装、配置改写与前台启动脚本生成 |
| `terminal/AnsiTextTest`、`terminal/ContainerShellManagerTest` | 终端输出的 ANSI 解析（颜色、加粗、回车退格覆盖、擦除行、过滤截断控制序列），以及未派生子进程 PID 时的会话终止安全守卫 |
| `VersionNumberTest` | 版本号比较（数字逐位比、正式版新于同号预发布）和解析 |
| `appupdate/AppReleaseTest` | 应用自更新：Release 解析与挑选 APK、校验行、更新说明排版 |
| `appupdate/AppUpdateClientTest` | 应用自更新下载：断点续传、断线后接着下、服务器不支持 Range 时从头下、断点续传响应判断、测速、字节格式化 |
| `appupdate/AppUpdateFilesTest`、`appupdate/AppPackageCheckTest` | 安装包命名与清理、能否覆盖安装、下载后核对包名版本号签名 |
| `backup/BackupArchivePlannerTest`、`backup/BackupArchiverAndStorageTest`、`backup/BackupScheduleTest` | 自动/手动备份：可用组件探测与多实例文件清单过滤、在线 SQLite 快照（`VACUUM INTO`）与双存储写入/清理、每 6/12 小时与每天/每周调度槽位计算 |
| `DisplayRefreshRateTest` | 同物理分辨率下最高刷新率模式筛选（仅超过 61Hz 时请求高刷） |
| `remote/RemoteManifestTest`、`remote/ManifestSignatureVerifierTest` | 远程公告定向过滤与动态排障热规则匹配、WebCrypto 与 Android `SHA256withECDSA` 跨端验签及防篡改 |
| `remote/OnlineHeartbeatThrottleTest`、`remote/PowerTelemetryTrackerTest` | 实时在线心跳节流、版本升级扣减与设备充放电/边充边掉能耗遥测归因 |
| `remote/AutoErrorExtractorTest` | 自动报错提取与指纹归类：提取 Python `Traceback` 与 MaiBot 1.4 宿主退出码 2 核心报错行、区分无栈退出码指纹并过滤协议端互斥与自定义源校验等前置提示 |
| `ui/remote/RemoteActionTargetTest` | 远程公告与热规则受控跳转动作解析，拒绝非 `https://` 外链与不安全 scheme |
| `ui/component/BounceOverscrollTest` | 列表越界橡胶阻尼曲线、顶部下拉视差与 1:1 反向回推消费 |
| `ui/component/CollapsingGlassHeaderTest` | 吸顶毛玻璃渐进顶栏的折叠进度计算与标题淡入淡出交接 |
| `ui/component/DebugWatermarkBackgroundTest` | Debug 包页面斜向开发中水印开关、深浅适配与瓦片尺寸计算 |
| `ui/component/FocusGuardContentTest` | 拦截卸载聚焦原生视图时的同步焦点重入分派策略与延迟聚焦判定 |
| `ui/component/HomeTwoPaneSpecTest` | 横屏 38:62 双栏布局断点与外边距规格计算 |
| `ui/component/LiquidGlassPhysicsTest`、`ui/component/LiquidHapticsTest`、`ui/component/LiquidSegmentedSelectorTest` | 液态玻璃按压拉伸几何、刻度线性震动节流与分段选择器滑块物理位置计算 |
| `ui/component/MaiDialogLayoutTest` | 弹窗 `Compact`/`Medium`/`Expanded` 三档在竖屏、手机横屏（含四周留白与软键盘收窄）和平板下的宽高、双列判定与按钮行自适应堆叠 |
| `ui/extension/ExtensionsPageTest` | 扩展组件页设备布局档位选择、顶栏桌宠运行阶段副标题与双栏选中切换 |
| `ui/home/HomePortraitNavigationTest`、`ui/home/WebUiLifecyclePolicyTest` | 竖屏底栏与 WebUI 侧边悬浮胶囊的几何定位与双向形变轨迹，以及退后台/内存紧缩时 WebUI 会话休眠判定 |
| `ui/home/PillTiltDamperTest` | 重力传感器屏幕坐标投影与侧边胶囊三级阻尼防抖换边 |
| `ui/home/WakeBootLogTest` | 唤醒页开机自检：正常三阶段、自动升级 MaiBot 时多出的一行和进度分段、容器出问题时进度条停住、端口被占时的提示 |
| `webui/WebUiRenderCrashGuardTest` | WebUI 内容进程崩溃后自动重开：2 分钟内最多 3 次，更早的崩溃不算 |
| `ui/oobe/OobeFlowScreenTest` | OOBE 布局模式与终端展开规则 |
| `ui/platform/MessagePlatformsPageTest` | 按窗口选排版（手机列表、横屏两栏、平板网格）、平台网格列数、选择器宽度、平台目录 |
| `ui/platform/QqClientButtonTest` | QQ 两种协议端的按钮：支持从自定义源安装与协议/来源确认、装好并启用后进设置；点没启用的那个先确认切换；停用的那个照样列出、不算运行中 |
| `ui/diagnostics/FeedbackDialogTest`、`ui/diagnostics/QqFeedbackGroupDialogTest` | 反馈弹窗里“诊断包包括什么”只列实际带上的；QQ 反馈群入群验证答案优先取线上更新的正式版版本号、未查到时回退当前版本 |
| `ui/settings/SettingsPageTest`、`ui/settings/AppUpdateDialogTest`、`ui/settings/MaiBotUpdateDialogTest` | 设置页分栏、自动备份时间弹窗宽度与外观主题摘要、应用与 MaiBot 更新弹窗按钮/文案 |
| `ui/splash/StartupSplashPageTest` | 启动页几何计算 |
| `ui/terminal/TerminalViewerStateTest`、`ui/terminal/ContainerTerminalColorsTest` | 终端输出（筛选、高亮、暂停新日志计数、拖选复制、解析缓存）与本机交互终端深浅 ANSI 259 色板、快捷按键序列翻译 |
| `ui/theme/ColorPaletteTest` | 深浅双色语义色板对比度、深色模式 OLED 纯黑 `#000000` 契约及 `AppThemeMode` 解析 |
| `webui/MaiBotWebUiTest` | WebUI 访问令牌与启动密码解析 |
| `webui/WebUiBridgeProtocolTest` | GeckoView 原生消息协议编解码（`Locale.GERMANY` 下保持标准小数点）与内置扩展 `manifest.json` / `content.js` 契约校验 |
| `webui/WebUiDesktopViewportTest` | 横屏桌面版的布局宽度（不小于 1040 宽，高度不设下限） |
| `webui/WebUiFileChooserTest` | 网页 accept 属性转成选文件页的 MIME 类型 |
| `webui/WebUiDownloadNamesTest` | 网页下载的文件名（download 属性、Content-Disposition 含 filename*、地址路径、按类型猜）、去掉非法字符、交给“另存为”的 MIME 类型与扩展名一致 |
| `webui/WebUiBlobReceiverTest` | 分块接收 Blob 下载：拼接、核对字节数、超限和坏数据丢弃、新文件顶掉没收完的旧文件、清理遗留临时文件 |
| `webui/WebUiPromptModelsTest`、`webui/WebUiPromptSettlementTest` | `<select>`/`<optgroup>` 树展平、关键字筛选、多选顺序、颜色选择器归一化解析与 `PromptSettlementGuard` 一次性结算防重入 |

改了这些逻辑要同步更新测试；新写的纯逻辑也照这个方式补测试。界面和容器命令靠真机验证。

## 真机调试

### 看日志

| logcat 标签 | 内容 |
| --- | --- |
| `TerminalLog` | 终端输出的每一行：MaiBot、NapCat、sshd、OOBE 命令、在线更新（D 级别） |
| `MaiDroidWebUi`、`MaiDroidGecko` | 内嵌 GeckoView 运行时初始化、内置扩展装载、页面加载、console 输出与桌面视口调整 |
| `MaiBotProcessSupervisor`、`MaiBotRuntimeService`、`RuntimeAutoStartReceiver`、`OobeSetupManager` | 进程监管、前台服务、开机与覆盖安装自启广播、首次引导 |

```bash
adb logcat -s TerminalLog
```

NapCat 刷屏时 logcat 缓冲区很快被冲掉。终端输出同时存在应用私有目录里（每次启动一份，见 [architecture.md](architecture.md) 的“日志”），debug 包可以直接读：

```bash
adb shell run-as org.maiwithu.maidroid ls files/diagnostics/logs files/diagnostics/crashes
```

### 调试 WebUI 页面

debug 包在 `WebUiRuntime` 开启了 GeckoView 远程调试与控制台输出：用 USB 连上开启调试的手机后，在电脑桌面端 Firefox 打开 `about:debugging` -> 启用 USB 设备即可检查 DOM、样式表、网络请求并调试内置扩展 `content.js`。

### 进入容器

```bash
adb shell run-as org.maiwithu.maidroid
```

在应用目录里用 `lib/arm64/libproot_exec.so`、设置 `PROOT_LOADER`，按 `ProotCommand` 的参数就能进入容器手动复现命令。

### 调试应用自更新

debug 包的签名和发布版不同，查到新版本也只会给“打开下载页”。要在真机上把“下载 -> 校验 -> 系统安装”走一遍，让它查一个本机的假 Release 源：

1. 用默认配置构建一个 debug 包（版本 B），算出它的 SHA-256；在电脑上起一个支持 Range 的静态服务，放这个 APK 和一份仿 `releases/latest` 的 JSON：`tag_name` 写 B 的版本号、`assets` 指向这个 APK，`body` 末尾照发布流程的格式写校验行，证书 SHA-256 填本机调试证书的（`apksigner verify --print-certs` 可以看）。
2. `adb reverse tcp:18080 tcp:18080` 后，把 `versionName`、`versionCode` 临时改得比 B 低，加 `-PappUpdateApiUrl=http://127.0.0.1:18080/latest` 构建版本 A 装到手机上（比手机上已装的旧时用 `adb install -r -d`）。别用 8000：手机上 MaiBot 自己占着 8000，`adb reverse` 会绑不上。
3. 在设置页点“应用版本”，走完下载、取消再继续、安装。非 GitHub 地址只走直连，不经镜像。荣耀、华为手机的系统安装器查验完还会转到应用市场的风险检查页（“应用未备案”），要在手机上手动确认才能继续安装。

`-PappUpdateApiUrl` 只影响本地构建，CI 和日常构建都用默认的 GitHub 地址。

### 调试 NapCat

NapCat 的 WebUI 端口和 token 在容器 `/root/napcat/config/webui.json`（默认 6099）。转发到电脑后在浏览器打开 `/webui/?token=<token>`：

```bash
adb forward tcp:16099 tcp:6099
```

想模拟“二维码已过期”，可以用 `run-as` 把 `cache/qrcode.png` 的修改时间改旧。

### 已知的坑

- `adb install -r` 会强停应用，NapCat 随之重启，QQ 需要重新扫码。
- `WebUiActivity` 没有导出，`adb shell am start` 启动不了，只能从主页或消息平台页进入。
- 用户切到 QQ 扫码再回来时，系统可能因配置变化重建 `MainActivity`。弹窗开关要用 `rememberSaveable`，判断“弹窗是不是被代码关掉的”之前先排除这一点。
- 部分厂商的安全键盘在密码框聚焦时禁止截屏，用 `adb shell input` 驱动界面时先收起键盘再截图。
- 容器里 `uv sync` 后 `uv.lock` 必然被改写，MaiBot 仓库的 `git status` 一直显示它被修改，这不是用户改动；在线更新统计“改过的源码”时会排除它。

## 代码约定

### 东西放哪

- 包按功能划分，职责见 architecture.md 的包结构表。不要再建 `screen`、`utils`、`common` 这类按技术分的包。
- 长生命周期的组件在 `AppDependencies` 里创建、用构造函数注入依赖，不写 `get(context)` 式的单例，也不要在 `object` 里放可变状态。
- 任何要在容器里跑的东西都写成 `ContainerScript`，放进所属模块的 `*Scripts` 对象，交给 `ContainerCommandRunner` 执行；不要自己拼 proot 命令行。
- 宿主侧文件位置放 `RuntimePaths`（运行时通用）或模块自己的 `*Files`；就绪判断放 `RuntimeReadiness`。

### 命名

- 类名、文件名说清“它是什么”：`*Manager` 管业务流程和界面状态，`*Supervisor` 管长驻进程，`*Scripts` 产出容器脚本，`*Files` 描述文件位置，`*State` 是界面状态。
- 用枚举表达有限的取值（`OobeStep`、`OobeTaskKind`、`RuntimeComponent`、`AccessMethod`、`NapCatLoginPhase`），不要用魔数和用于比较的显示文字。
- 不写全限定名，用 import。

### 界面

- 颜色只从 `ui/theme/Color.kt` 的深浅双色语义令牌取（随 `AppThemeMode` 自动切换），不在页面或通用控件里硬编码黑白底色与边框色；文字和图标的主色用 `TextPrimary`，次要文字用 `TextMuted`、`TextFaint`。
- 字号从 `TextSizes`、圆角从 `Corners` 取（都在 `ui/theme/Dimens.kt`，按角色分档），不在页面里写死 sp、dp。唤醒页、启动页的插画按设计稿等比缩放，是例外。
- 可点击的东西用默认的按压水波纹；只有遮罩、吞点击的全屏背景才写 `indication = null`，并在旁边注明原因。
- 页面切换动画用 `horizontalSlideTransition`，液态玻璃表面与控件统一使用 `LiquidGlass.kt` / `LiquidControls.kt`（如 `LiquidButton`、`LiquidToggle`），Activity 根 Compose 内容经 `setFocusGuardedContent` 挂载（拦截卸载聚焦原生视图时的焦点重入崩溃），内嵌 WebUI 统一使用 `WebUiSessionHost` 创建（传入宿主注册好的 `WebUiFileChooser`、`WebUiDownloads` 与初始主题底色，且强制 `GeckoView.BACKEND_TEXTURE_VIEW` 防止在 Compose 容器内打洞黑屏）。
- Compose 里放 `GeckoView` 必须显式设 `MATCH_PARENT` 布局参数，否则高度塌陷导致页面空白。
- 跨 Activity 重建要保留的界面状态用 `rememberSaveable` 或放进 `MainViewModel` 的 `SavedStateHandle`。

### 注释

- 注释和文档用中文。写清触发条件、执行顺序和原因，例如“克隆 -> 改名 -> 读一次 HEAD 确认可用；原因是 proot 的 --link2symlink……”。
- 每个文件的主类或主函数上写一句“它是什么、什么时候用”。
- 来自真机排查的结论（NapCat 的 ErrCode、GeckoView 的 TextureView 与 `MATCH_PARENT`）要写在代码旁边，免得后人“优化”掉。

### 提交

- 日常开发在 `dev` 分支，`main` 只接收从 `dev` 合入的发布内容。
- 提交信息用 Conventional Commits：`类型(作用域): 中文说明`，正文用中文写改了什么、为什么。
- 单个提交保持聚焦，增删合计建议不超过 800 行；大的重构拆成几步，每一步都能编译、测试通过。
- 不要把个人信息（姓名、昵称、账号、本机路径、设备序列号）写进任何受版本管理的文件。
- 用户可见的变化写进 `CHANGELOG.md` 的 `## [Unreleased]`。

# MaiDroid

你说得对，但是 MaiDroid 是一个面向 Android 设备的 MaiBot 运行方案，目标是在移动端完成容器环境准备、MaiBot 部署以及基础运行管理。

> [!TIP]
> 换新手机了？             <br>
> 那旧的呢                 <br>
> 当然是放……部署麦麦咯！    <br>

MaiDroid 是一个 Android 应用，用来在手机上运行 [MaiBot](https://github.com/Mai-with-u/MaiBot)（麦麦）。装好之后跟着引导点几下，旧手机就成了一台常驻的麦麦。整个过程不用 root，不需要电脑，也不用自己搭 Linux 环境。

[下载最新版本](https://github.com/Mai-with-u/MaiDroid/releases/latest) · [反馈问题](https://github.com/Mai-with-u/MaiDroid/issues/new/choose) · [开发文档](#开发)

MaiBot 是 Python 项目，要在 Linux 环境里跑。MaiDroid 的 APK 里带着一份 Debian 系统镜像和 [PRoot](https://github.com/proot-me/proot)，第一次启动时解开，MaiBot 就跑在这个藏在应用里的小 Linux（下文叫容器）里。MaiDroid 负责安装、启动和看守它，还把 MaiBot 的 WebUI 直接嵌进应用，在手机上就能完成配置。

## 能做什么

- 引导安装：第一次打开时按提示授权、准备容器、安装 MaiBot。哪一步失败，页面上会写原因，点按钮就能重试。
- 常驻运行：前台服务托管 MaiBot，意外退出会自动重启，开机后自动拉起（需要系统允许自启动）。
- 安全退出：设置页最底下的“安全退出”先让麦麦保存好数据、QQ 正常下线，再关闭 MaiDroid，不用去系统设置里强行停止。
- 在手机上管理 MaiBot：主页的 WebUI 页签就是 MaiBot 自己的管理界面，导出、下载、上传按钮都能用，横屏时按桌面版显示。
- 接入 QQ，有三种方式：用 NapCat 或 SnowLuma（实验性）扫码登录个人 QQ（两者二选一），或者填 QQ 开放平台的 AppID 和 AppSecret 使用官方机器人。
- 扩展组件：内置悬浮桌宠（支持惯性滑行、撞墙回弹、缩放调整与探索记录独立查看页）。
- 自动备份：支持按每 6/12 小时、每日或每周定时备份 MaiBot 配置、记忆库、插件及 QQ 协议端数据，支持默认 `/sdcard/MaiDroid/Backups` 与自定义 SAF 目录双模式。
- 外观与镜像源：支持跟随系统 / 浅色 / OLED 纯黑深色外观；GitHub、Debian APT 与 PyPI 镜像源支持自动测速择优、固定预设或手动填入自定义地址。
- 更新：设置页可以直接更新容器里的 MaiBot，也能检查、下载并安装 MaiDroid 自己的新版本。
- 如果手动替换过源码、丢失 Git 仓库或损坏 Python 环境，可在「设置 → MaiBot 更新 → 恢复官方安装」恢复官方代码并原地同步依赖。配置、记忆库和自装插件留在原位。更新会覆盖 Git 管理的文件，不另建整目录备份，请事先保存源码改动。
- 看日志与本地终端：终端页汇总容器里所有进程的输出，可以筛选、暂停、多选复制；基础容器就绪后，在安装引导或主页的终端页横滑或切换顶栏，确认风险后即可进入交互式 bash，无需电脑或 SSH 也能现场排障。
- 看文件：系统“文件”应用的侧边栏里会出现“MaiBot”和“MaiDroid 容器”两个位置，MT 管理器这类支持 SAF 的文件管理器也能添加。
- 容器 SSH（可选）：在设置页打开后，可以用电脑连进容器排查问题。

## 快速开始

需要一台 arm64 的手机，系统 Android 8.0 以上，并且能联网：安装时要从 GitHub 和镜像下载 MaiBot 和它的依赖。容器和依赖要占不少存储，请留够空间。

1. 到 [Releases](https://github.com/Mai-with-u/MaiDroid/releases) 下载最新的 APK，安装。
2. 打开应用，阅读并同意用户协议和隐私协议（内容来自 MaiBot）。
3. 首次引导共三步。
   - 授予权限：消息通知为核心保活必开权限；忽略电池优化与外部存储（默认目录自动备份/挂载 `/sdcard` 时用到）按需可选，之后也可以在设置里随时调整。
   - 配置容器：解包 Debian 和 proot，装 git、curl。
   - 安装 MaiBot：下载源码，装 Python 依赖，启动并等 WebUI 能打开。这一步最久，取决于网速和手机性能。
4. 进入主页后，WebUI 页签里就是 MaiBot 的管理界面，模型、人设这些配置在这里完成，具体含义见 [MaiBot](https://github.com/Mai-with-u/MaiBot) 的文档。
5. 想让麦麦上 QQ，切到“消息平台”页签，选一种方式安装。
   - NapCat：首次安装前需先填入自定义仓库地址或 `NapCat.Shell.zip` 直链，确认提示后自动安装。装好后点击设置会弹出二维码，用 QQ 扫码登录；掉线或换号可重新扫码，安装源也可在配置弹窗里更换或覆盖重装。对 MaiBot 有最低版本要求，版本低时先去“设置 > MaiBot 更新”升级。
   - SnowLuma：同样由你填入自定义仓库地址或 `linux-arm64` 的 `.tar.gz`/`.tgz` 直链，并先看过 SnowLuma 的用户协议、隐私政策与来源确认后再下载安装。装好后点设置会打开 QQ 窗口，画面就是容器里 QQ 的登录窗口，用 QQ 扫上面的二维码登录，窗口里的按钮也能直接点。和 NapCat 只能用一个，点另一个时会先问要不要切换；对 MaiBot 版本的要求和 NapCat 一样。
   - QQ 官方机器人：先到 [q.qq.com](https://q.qq.com) 申请机器人，把 AppID 和 AppSecret 填进弹窗。群聊里要 @机器人 才会收到消息，这是 QQ 开放平台的规则。连接失败时，卡片上会写具体原因，比如 IP 不在白名单、凭据错误。
6. 国产系统常在后台杀应用。到“设置 > 权限管理”把通知、关闭电池优化、自启动和后台活动、多任务加锁都设上，麦麦才能一直在线。

### 用麦麦做手机助理（Android 12 及以上）

1. 启动 MaiBot，在「扩展组件 → 悬浮桌宠」里先连通一次桌宠，选好要对话的机器人。之后可以关掉悬浮窗，保持 MaiBot 在线。
2. 在同一页的「麦麦智能助理」里把 MaiDroid 设为默认数字助理，按需授权麦克风。如果手机支持，在系统设置中把长按电源键设为唤起默认助理，也可以用系统助理手势。
3. 解锁后唤起麦麦。语音识别结束后自动发送，朗读完回复会继续听下一句。点「打断」可以中断播报，点「暂停」可以改用键盘。识别和朗读依赖手机的中文语音服务，服务可能联网。
4. 想问当前页面的内容，先点「附上本屏」，再问“这个报错怎么解决？”截图取自唤起那一刻，只随下一条消息发送。收起后再唤起才能获取新截图。系统没提供截图时，请检查默认助理的截图权限，受保护的页面可能无法分享。

系统提供截图时，助理在内存里生成一张缩略图，用于本地玻璃折射和分享预览，未提供截图时使用渐变背景。只有点选「附上本屏」并发送后，截图才会进入桌宠聊天记录，可能发给配置的云端模型。分享前请检查有没有密码、验证码等隐私内容。读图效果取决于 MaiBot 配置的图像识别能力。

#### 给助理选择 Live2D 形象

在「悬浮桌宠 → 麦麦智能助理」点「导入 Live2D」，选择自己的 ZIP。压缩包里需有且仅有一个 `.model3.json`，保留其引用的 `.moc3`、PNG 纹理和物理文件的相对目录。可选的 `.cdi3.json` 能帮助识别前倾和手臂参数。具体动作取决于模型绑定。当前支持 MOC3 格式版本 1–5，单张纹理不超过 4096 × 4096。

首次导入会下载并校验渲染组件，模型留在手机本地。助理把聆听、思考、朗读等状态交给模型，截图和聊天内容不会传入模型页面。未导入或移除模型后，只显示带水波动画的对话窗。

轻点头顶，角色会先吃一惊，再害羞地移开视线。按住或来回摸摸头发约两三秒，角色会慢慢闭眼微笑，松手后恢复。脸红等表情取决于模型参数。触摸只在本地画布内处理，不会发送聊天消息。

试试轻戳脸颊、连续戳三下，或在摸头后再戳一次。角色会根据刚才的互动做出不同反应，收起助理后清空这段记忆。带「呆毛」参数的模型还可以试着轻碰头顶的发梢。待机时角色会偶尔张望、点头，久等后打哈欠、打盹，触摸或开始对话就会醒来。

模型显示时，左右倾斜或轻轻左右摇动手机，角色会尝试保持平衡。没有加速度传感器时仍可触摸互动。传感器数据仅在本地处理，收起助理后停止采样。

上下拖动玻璃卡片顶部的把手或标题，角色会随卡片起伏，松手后一起弹回原位。长回复可在正文区域滚动。具体姿势取决于模型的关节和参数。可以用手机截取助理界面，截图中可能包含对话和屏幕缩略图。

## 工作原理

### 整体结构

```mermaid
flowchart TB
    You(["你"])

    subgraph Phone["手机"]
        subgraph App["MaiDroid 应用"]
            UI["界面<br/>引导安装、WebUI、消息平台、<br/>设置、终端输出"]
            Svc["前台服务<br/>常驻通知，防止被系统回收"]
            Runner["命令执行器<br/>把脚本翻译成 proot 命令，<br/>在容器里执行"]
        end

        subgraph Box["容器（proot + Debian，不需要 root）"]
            MaiBot["MaiBot（麦麦）<br/>WebUI：127.0.0.1:8001"]
            Adapter["适配器插件<br/>SnowLuma 适配器或<br/>QQ 官方机器人适配器<br/>由 MaiBot 加载"]
            NapCat["NapCat 或 SnowLuma<br/>+ LinuxQQ（二选一）<br/>OneBot 服务：127.0.0.1:8095"]
            Sshd["sshd（可选）"]
        end
    end

    subgraph Net["互联网"]
        direction LR
        Mirror["GitHub 与镜像<br/>MaiBot 源码、适配器、依赖"]
        LLM["大模型服务<br/>在 MaiBot WebUI 里配置"]
        QQ["QQ 服务器"]
        QQBot["QQ 开放平台<br/>官方机器人接口"]
    end

    You --> UI
    UI -->|"安装、更新、配置"| Runner
    Svc -->|"启动、重启、停止"| Runner
    Runner ==>|"proot 进入容器执行"| Box
    UI -.->|"GeckoView 直接访问"| MaiBot

    MaiBot --- Adapter
    Adapter <-->|"OneBot WebSocket"| NapCat
    MaiBot --> LLM
    NapCat <--> QQ
    Adapter <-->|"官方机器人"| QQBot
    Runner -.->|"安装和更新时下载"| Mirror
```

应用这一侧有三样东西。界面只显示状态、响应点击，自己不跑命令。前台服务负责让进程不被系统回收，并在需要时启停容器里的程序。所有要在容器里执行的命令，不管是安装、更新还是启动，都交给同一个命令执行器。

容器是 APK 自带的 Debian，靠 proot 把它的目录当作“根目录”，所以不需要 root。里面跑着 MaiBot、NapCat 或 SnowLuma（装了、启用了才有）和 sshd（开了才有）。

容器外面还有三个对象：MaiBot 要访问的大模型服务，QQ 那一侧，以及安装和更新时下载东西用的 GitHub 和镜像。

### 进程和端口

| 进程 | 位置 | 端口 | 谁看守 |
| --- | --- | --- | --- |
| MaiBot | 容器的 `/opt/MaiBot`，用 uv 0.13.0 同步依赖，直接用 `.venv/bin/python bot.py` 启动 | WebUI 在 `127.0.0.1:8001` | `MaiBotProcessSupervisor`：意外退出后隔 5 秒重启，之后翻倍，最长隔 1 分钟 |
| NapCat 和 LinuxQQ | 容器的 `/root/napcat` | OneBot WebSocket 在 `127.0.0.1:8095`，NapCat 自己的管理页在 `127.0.0.1:6099` | `NapCatProcessSupervisor`：意外退出按 5 秒起翻倍整树重启，连续 3 次仍不稳后停下等手动处理 |
| SnowLuma 和 LinuxQQ（和 NapCat 二选一） | 容器的 `/root/snowluma` | OneBot WebSocket 同样在 `127.0.0.1:8095`，SnowLuma 管理页默认在 `127.0.0.1:5099` | `SnowLumaProcessSupervisor`：容器内先尝试原地重启 Node 保登录态，整树意外退出按 5 秒起翻倍重启，连续 3 次后挂起冷却 10 分钟再自动重试 |
| sshd | 容器内，设置页打开才启动 | 默认 2222 | `ContainerSshManager` |

这些进程都由前台服务托管，服务销毁时依次停掉 sshd、NapCat、SnowLuma、MaiBot。

### 首次安装做了什么

```mermaid
flowchart LR
    P["第一步<br/>授予权限"]

    subgraph S1["第二步：配置容器"]
        direction TB
        A["解包 Debian 和 proot"] --> B["装 git、curl、CA 证书"]
    end

    subgraph S2["第三步：安装 MaiBot"]
        direction TB
        C["克隆源码<br/>经 GitHub 镜像"] --> D["装 uv 和 Python<br/>uv sync 装依赖"] --> E["启动 MaiBot<br/>等 WebUI 能访问"]
    end

    H["进入主页"]

    P --> S1 --> S2 --> H
```

解包时先写到临时目录，全部完成后再改名，中途被杀也不会留下半成品。每一段脚本都可以重复执行，已经就绪的部分会自己跳过，所以失败后重试不会从头再来。国内直连 GitHub 不稳定，克隆和下载会依次尝试多个镜像。

### 一条 QQ 消息的路径

```mermaid
sequenceDiagram
    participant Q as QQ 服务器
    participant N as NapCat（容器里的 QQ）
    participant A as SnowLuma 适配器插件
    participant M as MaiBot
    participant L as 大模型服务

    Q->>N: 有人发来消息
    N->>A: 经 OneBot WebSocket 转发
    A->>M: 转成 MaiBot 能处理的消息
    M->>L: 请求生成回复
    L-->>M: 回复内容
    M->>A: 交出回复
    A->>N: 经同一条连接送回
    N->>Q: 以你登录的 QQ 发出
```

适配器是 MaiBot 的插件，装在活跃 MaiBot 实例（旧单实例为根目录 `/opt/MaiBot`，多实例宿主为 `bots/<id>/`）的 `plugins` 目录里（新版 QQ 官方机器人适配器已随 MaiBot 内置于源码 `src/plugins/built_in/`）。装好或改了配置之后要重启 MaiBot 才会加载，MaiDroid 会自己处理。上图是 NapCat 那条路，用的是 SnowLuma 适配器（MaiBot-SnowLuma-Adapter，界面上叫“QQ 适配器”）。SnowLuma 那条路只是把 NapCat 换成 SnowLuma，地址、端口和适配器都不变；QQ 官方机器人那条路没有 NapCat，由 QQ 官方机器人适配器（内置插件或 MaiBot-QQ-Adapter）直接连 QQ 开放平台。几个名字的区别见 [消息平台接入](docs/platforms.md) 的术语表。

### 代码在哪

代码在 `app/src/main/java/org/maiwithu/maidroid/` 下，按功能分包。

| 想看什么 | 去哪里 |
| --- | --- |
| 各组件在哪创建、谁依赖谁 | 根包的 `AppDependencies` |
| 界面 | `ui/`，按页面分为 `oobe`、`home`、`platform`、`extension`、`settings`、`diagnostics`、`cleanup`、`remote`、`terminal`、`splash`，公共液态玻璃与弹窗组件在 `component`，深浅双色与字体在 `theme` |
| 首次引导的安装步骤 | `oobe/` |
| 容器怎么搭、命令怎么跑、镜像源怎么测速 | `runtime/`：路径、就绪检查、proot 命令与交互 Shell、脚本执行、资源解包、GitHub/APT/PyPI 镜像管理与测速、DNS、时区 |
| MaiBot 的安装、启动、更新 | `maibot/`，在线更新在 `maibot/update/` |
| QQ 接入 | `platform/napcat/`、`platform/snowluma/`、两者共用的 `platform/qq/`、`platform/qqofficial/` |
| 悬浮桌宠与扩展组件运行时 | `pet/` 与 `ui/extension/` |
| 自动与手动配置/记忆库备份 | `backup/` 与 `ui/settings/BackupSettings*` |
| 前台服务、开机/升级自启、安全退出 | `service/` |
| 错误码、打码诊断与闪退记录 | `diagnostics/` |
| 容器缓存清理 | `cleanup/` |
| 嵌入的 MaiBot WebUI | `webui/`：GeckoView 运行时与会话宿主、网页原生弹窗调度、原生消息桥接、内置 WebExtension、令牌、横屏桌面版、两指滚动、上传、下载 |
| 容器 SSH | `ssh/` |
| 系统“文件”应用里的 MaiBot 目录 | `files/` |
| MaiDroid 自己的更新 | `appupdate/` |
| 远程公告、动态排障热规则与匿名统计 | 客户端在 `remote/` 与 `ui/remote/`，配套 Cloudflare Worker + D1 服务端在仓库根目录 `cloud-worker/` |
| 权限、设置与外观策略、终端输出与本地交互 Shell | `permission/`、`settings/`、`terminal/` |

更细的分层、启动流程和各类的职责见 [架构总览](docs/architecture.md)。

## 常见问题

### 需要 root 吗？

不需要。容器靠 proot 运行，不改系统分区。

### 数据放在哪，卸载会怎样？

MaiBot 的源码、配置、日志和数据都在容器里，容器在应用的私有目录中。可以通过系统“文件”应用的“MaiBot”入口查看和编辑。卸载应用会清掉容器里的全部数据，要留的内容先用 WebUI 的数据迁移功能导出。

### 怎么更新？

MaiBot 在设置页的“MaiBot 更新”里更新，弹窗底部还能在正式版（上游 main 分支）和测试版（dev 分支）之间切换。MaiDroid 自己可以在设置页的“应用版本”里检查、下载和安装更新。Release 包用同一把密钥签名，可以直接覆盖安装。自己用 debug 构建的包签名不同，换成 Release 包之前要先卸载。

### 国内网络装不上怎么办？

MaiBot 源码、适配器、uv、Python 以及来自 GitHub 的自定义 QQ 协议端仓库或发行包，都会依次尝试多个 GitHub 镜像和直连，系统包用清华源。非 GitHub 直链走直连。LinuxQQ 支持断点续传与失败重试：在 NapCat 路径下从腾讯官方地址下载并在 404 时立即切换备选官方构建，在 SnowLuma 路径下先从腾讯官方下载、失败时再经 GitHub 镜像兜底。

### 出问题了怎么反馈？

报错提示处或“设置 > 反馈问题”弹窗里可以直接导出脱敏诊断包 zip（已自动对令牌、密钥、QQ 号、手机号与公网 IP 打码），把 zip 发进“设置 > QQ 反馈群”【麦麦不吃苹果派】（750194887）即可快速定位原因；也可以点“去 GitHub 反馈”复制摘要日志并到 [Issues](https://github.com/Mai-with-u/MaiDroid/issues/new/choose) 选对应的模板提交。若自行复制原始终端，请务必先把令牌、API Key、QQ 号这类敏感信息打码。

MaiBot 相关报错请去 [MaiBot](https://github.com/Mai-with-u/MaiBot/issues)，QQ 协议侧的问题请提交到你所用 QQ 协议端的对应仓库，看你用的是哪一个。

## 现状

上面列的功能都已经可用。还没做完的有：

- Android 与 MaiBot 之间的最终通信协议还在收敛。
- 稳定的消息闭环、健康检查和错误提示还需要补齐。
- 无障碍、输入法、通知监听这类手机侧的能力还没有全部落地。
- 消息平台目前只接入了 QQ。Discord、WhatsApp、Signal 在界面里标着“暂未适配”。
- SnowLuma 还是实验性的，问题请随时反馈。SnowLuma 发行包由用户通过自定义仓库或直链指定，其配套 LinuxQQ 因注入组件兼容限制仍绑定固定版本。

## 开发

环境要求、Git Bash 下的注意事项和真机调试方法见 [开发指南](docs/development.md)。

在 Windows PowerShell 中构建调试包：

```powershell
.\gradlew.bat assembleDebug
```

运行单元测试：

```powershell
.\gradlew.bat testDebugUnitTest
```

构建产物通常位于 `app/build/outputs/`。

日常开发在 `dev` 分支，提交 PR 请以 `dev` 为目标。提交改动前请先读 [贡献指南](docs/contributing.md)：MaiBot 会持续更新，所以非必要不做只对特定版本生效的修改，也不建议改动 MaiBot 本身。里面还要求目录结构一眼能看懂、术语不能误导人、文档和代码一起更新。发布新版本和签名的流程也写在那里。

文档索引：

- [架构总览](docs/architecture.md)：分层、各包职责、启动流程、前台服务与长驻进程
- [容器运行时](docs/container-runtime.md)：文件布局、proot 命令、首次引导每一步、MaiBot 启动与在线更新、容器 SSH
- [消息平台接入](docs/platforms.md)：QQ 官方机器人、NapCat、SnowLuma 客户端，以及新增平台的步骤
- [开发指南](docs/development.md)：构建、测试、真机调试、代码约定
- [贡献指南](docs/contributing.md)：对 MaiBot 的改动原则、可维护性要求、发布与签名

## 开源许可

MaiDroid 以 [GNU General Public License v3.0](https://github.com/Mai-with-u/MaiDroid/blob/main/LICENSE)（GPL-3.0）发布，完整条款见仓库根目录的 [LICENSE](https://github.com/Mai-with-u/MaiDroid/blob/main/LICENSE)。

- 运行时在设备上安装的 [MaiBot](https://github.com/Mai-with-u/MaiBot)（GPL-3.0）、[MaiBot-SnowLuma-Adapter](https://github.com/Mai-with-u/MaiBot-SnowLuma-Adapter)（插件清单声明为 GPL-3.0 或更高版本）和 [MaiBot-QQ-Adapter](https://github.com/Mai-with-u/MaiBot-QQ-Adapter)（MIT）不随 APK 分发，各自遵循其仓库中的许可证。
- NapCatQQ 与 SnowLuma（含其闭源专有组件）均不随 APK 分发，也不在应用内写死第三方下载源；仅在用户自行填写仓库或发行包直链并确认协议与来源提示后下载部署到设备容器，各自遵循其上游许可证与使用条款（限非商业用途的条款请在使用前自行确认）。
- APK 内置的容器运行资源（Termux bootstrap、[PRoot](https://github.com/proot-me/proot) 及相关依赖包、Debian rootfs）与内嵌网页引擎 [Mozilla GeckoView](https://firefox-source-docs.mozilla.org/mobile/android/geckoview/)（MPL-2.0）同样保留各自的许可证。
- 唤醒页使用的等宽字体 [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono) 随 APK 分发，以 [SIL Open Font License 1.1](https://openfontlicense.org) 发布。

## 致谢

- [MaiBot](https://github.com/Mai-with-u/MaiBot)：MaiDroid 要在手机上运行的 AI 智能体本体
- [NapCatQQ](https://github.com/NapNeko/NapCatQQ) 与 SnowLuma 生态：由用户自主配置协议端来源，让 MaiBot 通过 OneBot 接入 QQ
- [MaiBot-SnowLuma-Adapter](https://github.com/Mai-with-u/MaiBot-SnowLuma-Adapter)：MaiBot 的 SnowLuma 适配器（界面上叫“QQ 适配器”），通过 OneBot 接入个人 QQ 时用它收发消息
- [MaiBot-QQ-Adapter](https://github.com/Mai-with-u/MaiBot-QQ-Adapter)：直连 QQ 开放平台的 MaiBot 适配器，提供 QQ 官方机器人接入
- [Termux](https://github.com/termux/termux-packages)：容器引导环境（bootstrap）与 proot 相关软件包的来源
- [PRoot](https://github.com/proot-me/proot)：无需 root 即可在 Android 上运行 Debian 容器

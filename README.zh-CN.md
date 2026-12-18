<p align="center">
  <img src="iosApp/iosApp/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png" width="80" height="80" alt="Termish 图标" />
</p>

<h1 align="center">Termish</h1>

<p align="center"><strong>远程工作，装进口袋。</strong></p>
<p align="center">终端优先的手机远程工作台：Termish → Herdr → Codex。</p>

<p align="center">
  <a href="https://download.termish.dev/downloads/termish.apk"><strong>下载 Android 版</strong></a> ·
  <a href="CONTRIBUTING.md#ios">构建 iOS 版</a> ·
  <a href="https://termish.dev">官网</a> ·
  <a href="#快速上手">快速上手</a> ·
  <a href="README.md">English</a>
</p>
<p align="center">
  <a href="https://github.com/ttermish/termish/releases/latest"><img src="https://img.shields.io/github/v/release/ttermish/termish?color=10b981" alt="最新版本" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="MIT 许可证" /></a>
</p>

## 下载

| 平台 | 获取 Termish |
| --- | --- |
| Android 8.0+ | [下载签名 APK](https://download.termish.dev/downloads/termish.apk)，按系统提示允许从此来源安装应用。 |
| iOS | 使用 macOS 和 Xcode，按照 [iOS 构建指南](CONTRIBUTING.md#ios)运行。目前尚无公开的 App Store 下载入口。 |

[版本说明与全部安装包](https://github.com/ttermish/termish/releases/latest) · [SHA-256 校验和](https://download.termish.dev/downloads/SHA256SUMS)

<p align="center">
  <img src="docs/screenshots/terminal-zh.png" width="190" alt="Termish 终端中的 Herdr 工作区、手机快捷键与远程画面悬浮小窗" />
  <img src="docs/screenshots/hosts-zh.png" width="190" alt="Termish 主机列表，提供远程终端、Herdr、文件管理和远程画面快捷入口" />
  <img src="docs/screenshots/files-zh.png" width="190" alt="通过 SFTP 浏览通用项目的文件夹与文件操作" />
</p>
<p align="center"><sub><strong>Herdr + 终端 · 主工作区</strong> · 主机列表 · SFTP 文件。终端图中的悬浮小窗就是远程画面。三张图均采用与 <a href="https://termish.dev">termish.dev</a> 一致的 iOS 设备展示风格。</sub></p>

## 快速上手

1. **从主机列表开始。** 在「主机」页点击 `+`，填写 SSH 地址、用户名和密码或私钥。
   首次连接时核对服务器的主机密钥指纹。每台主机都能直接打开远程终端、Herdr、文件管理或远程画面。
2. **进入 Herdr。** 从主机菜单点击 **Herdr**。远程未安装时，Termish 会提供引导安装，
   完成后在 SSH 或 Mosh 终端中打开工作区。
3. **沿用终端工作流开发。** 在 Herdr 里启动 Codex，描述任务、查看执行输出；需要时上传截图或文件，
   通过远程画面查看实际界面，然后回到终端继续操作。

如果你已经在用 Herdr App，进入「工作区 → Herdr App」连接主机，按主机筛选或搜索会话。
点眼睛图标可先只读查看输出，再决定是否接管。在「工作区 → 全部连接」中可查看会话并单独断开。

使用 Mosh 时，在主机连接设置中选择 **Mosh**。远程需要 `mosh-server` 和可访问的 UDP 端口；
服务缺失时，Termish 会提供引导安装。希望终端程序在客户端断开后继续运行，可以配置
`tmux new -A -s main` 等启动命令。

## 为什么选择 Termish？

| 核心能力 | 可以做什么 |
| --- | --- |
| **主机列表与会话** | 集中管理直连 SSH、Mosh 与 ProxyJump 跳板机主机，支持批量粘贴 `~/.ssh/config` 导入；从主机一键进入远程终端、Herdr、文件管理或远程画面，并查看活跃会话。 |
| **终端优先的 Herdr 工作区** | 保留熟悉的终端工作方式：进入 Herdr，运行 Codex 或 Pi，切换工作区并查看实时任务输出。Termish 通过 SSH 或 Mosh 启动 Herdr，缺失时可在手机上引导安装。 |
| **远程画面** | 支持悬浮小窗与顶部零遮挡全屏模式，配合右下角悬浮胶囊与控制中心卡片；提供直触、触控板模式（长按拖动窗口、双指右键、Mac 三指手势）、虚拟鼠标、Mac 快捷键网格、多显示器切换、高锐度文字模式（`HD+`）、双向剪贴板同步与一键传文件到桌面。 |
| **手机上的开发闭环** | 支持全量 scrollback 搜索高亮、终端内联图片显示（iTerm2 OSC 1337 / Kitty Graphics）、点击 URL 或远端路径直达 SFTP、SSH 本地端口转发（点击 `localhost:<port>` 自动转发打开）以及后台任务完成通知（`OSC 9` / `OSC 777` / `BEL`）。 |
| **SSH + Mosh 会话** | 打开多个终端标签（宽屏/横屏支持左右双栏分屏），运行 tmux、vim、htop 或任意 TUI。Mosh 支持网络漫游与本地回显预测，改善高延迟连接下的输入体验。 |
| **适合手机的文件与输入** | 通过 SFTP 上传、下载、搜索和整理远程文件，支持含 SVG 的图片预览、视频边播边加载与进度拖动；终端提供 CTRL / ALT / ESC 快捷工具栏、触屏手势和中文输入法支持。 |
| **自己的主机与凭据** | 直连服务器，保存的密钥由 Android Keystore 或 iOS Keychain 保护。无需 Termish 账号，无遥测，也无需托管中转服务。 |

还提供中英文界面、深浅色主题、终端配色和快捷命令。

## 主工作流如何运行

手机通过 SSH 或 Mosh 直连开发机。从**主机列表**进入后，主路径是
**Termish → Herdr → Codex**：Herdr 和编码工具运行在远程机器，手机提供终端、输入、传文件和远程画面。
远程没有 Herdr 时，可直接在 App 内引导安装。整个连接中没有 Termish 中转服务，也不需要注册账号。

远程画面使用带部署版本的电脑端服务，运行在图形登录会话中，由 App 引导安装并通过 SSH 访问。
独立源码、配置与诊断方式详见 [远程画面服务文档](docs/screen-service.md)。
macOS 使用 Python 会话服务、ScreenCaptureKit/CoreGraphics 原生采集与 VideoToolbox 编码。
认证会话会唤醒显示器并临时保持电源活动，断开后释放。需授予系统录屏权限，
使用稳定签名证书可保留 Helper 升级时的授权身份。
Linux 继续使用预编译 Rust 服务，支持 X11/Wayland 的 arm64、x86_64 架构；电脑端无需 Rust 编译器。
Linux 通过托盘菜单和应用列表中的管理窗口提供会话管理功能，GNOME 无托盘支持时也可使用。
自动探测 NVENC、QSV、VAAPI 硬件编码，不可用或推流失败时回退软件编码。
锁屏期间的采集与控制仍受当前桌面的安全策略限制。

## 隐私与连接行为

- **直连主机：** Termish 校验 SSH 主机密钥，通过平台安全机制保存凭据。
- **可选外部服务：** 配置的语音识别服务会接收使用该功能所需的内容，也可能按用量收费。
- **后台限制：** iOS 进入后台后会挂起应用，部分 Android 设备也会限制后台连接。
  返回应用时会重新连接；终端持久会话可配合 tmux 或 Mosh。

[隐私政策](docs/appstore/privacy-policy.md) · [报告安全问题](SECURITY.md)

## 构建与测试

Android 开发需要 JDK 17、Android SDK 与 rustup 管理的 Rust，在 `ANDROID_HOME` 或 `local.properties` 中设置 SDK 路径：

```bash
git clone https://github.com/ttermish/termish.git
cd termish
./gradlew :composeApp:assembleDebug
```

Debug 构建不需要发布签名密钥。单元与集成测试、iOS 构建步骤和开发约定见 [贡献指南](CONTRIBUTING.md)。

## 项目与文档

| 组成部分 | 源码 / 文档 |
| --- | --- |
| 移动应用 | [共享界面与平台代码](composeApp/src) · [架构](docs/architecture.md) |
| 终端与输入 | [终端模拟器](docs/terminal-emulator.md) · [输入管线](docs/input-pipeline.md) |
| 连接与文件 | [SSH](docs/ssh-transport.md) · [Mosh](docs/mosh.md) · [SFTP](docs/sftp.md) |
| 加密 | [实现与威胁模型](composeApp/src/commonMain/kotlin/dev/termish/crypto/README.md) |
| 官网 | [termish.dev](https://termish.dev) · [官网仓库](https://github.com/ttermish/termish-website) |

基于 Kotlin 与 Compose Multiplatform，共享纯 Kotlin 终端和 Mosh 客户端；
Android 使用 sshj，iOS 使用 libssh2。

## 参与贡献与反馈

欢迎用中文或英文提交问题、改进文档和贡献代码。请阅读 [贡献指南](CONTRIBUTING.md)
和 [行为准则](CODE_OF_CONDUCT.md)。

[报告问题或提出建议](https://github.com/ttermish/termish/issues) ·
[更新日志](CHANGELOG.md) · [联系我们](mailto:ttermish@gmail.com)

## 许可证

Termish 原始源码与文档采用 [MIT 许可证](LICENSE)。第三方组件及内置字体保留各自的许可证，
详见 [NOTICE](NOTICE) 与 [LICENSES](LICENSES/)。

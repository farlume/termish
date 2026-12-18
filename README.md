<p align="center">
  <img src="iosApp/iosApp/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png" width="80" height="80" alt="Termish logo" />
</p>

<h1 align="center">Termish</h1>

<p align="center"><strong>Your remote workspace, in your pocket.</strong></p>
<p align="center">A terminal-first mobile workspace for the way you actually work: Termish → Herdr → Codex.</p>

<p align="center">
  <a href="https://download.termish.dev/downloads/termish.apk"><strong>Download Android</strong></a> ·
  <a href="CONTRIBUTING.md#ios">Build for iOS</a> ·
  <a href="https://termish.dev">Website</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="README.zh-CN.md">简体中文</a>
</p>
<p align="center">
  <a href="https://github.com/ttermish/termish/releases/latest"><img src="https://img.shields.io/github/v/release/ttermish/termish?color=10b981" alt="Latest release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="MIT license" /></a>
</p>

## Download

| Platform | Get Termish |
| --- | --- |
| Android 8.0+ | [Download the signed APK](https://download.termish.dev/downloads/termish.apk). Allow installation from this source when prompted. |
| iOS | Build with macOS and Xcode using the [iOS guide](CONTRIBUTING.md#ios). No public App Store download is available yet. |

[Release notes and all assets](https://github.com/ttermish/termish/releases/latest) · [SHA-256 checksums](https://download.termish.dev/downloads/SHA256SUMS)

<p align="center">
  <img src="docs/screenshots/terminal-en.png" width="190" alt="Herdr workspace in the Termish terminal, with the mobile key toolbar and a floating remote-screen window" />
  <img src="docs/screenshots/hosts-en.png" width="190" alt="Termish host list with shortcuts for Terminal, Herdr, Files and Screen" />
  <img src="docs/screenshots/files-en.png" width="190" alt="SFTP browser showing a generic project's folders and file actions" />
</p>
<p align="center"><sub><strong>Herdr + terminal · main workspace</strong> · Hosts · SFTP files. The terminal capture includes the floating remote-screen window. All three use the same iOS device presentation as <a href="https://termish.dev">termish.dev</a>.</sub></p>

## Quick start

1. **Start from Hosts.** Open Hosts → `+`, enter the SSH address, username and
   password or private key. Verify the server's host key fingerprint on first connection.
   Each host menu opens Terminal, Herdr, Files or remote screen.
2. **Open Herdr.** Use the **Herdr** entry from the host. If it is not on the
   remote yet, Termish offers guided installation, then opens the workspace in
   the SSH or Mosh terminal.
3. **Keep coding in your terminal workflow.** Start Codex from Herdr, give it a
   task, follow its output, upload a screenshot or file when useful, inspect the
   result through the remote-screen window, then return to the terminal.

If you already use Herdr App, open **Workspace → Herdr App** and connect a
host. Filter by host or search for a session. Tap the eye icon to preview
output before taking over. **Workspace → Connections** lists open sessions
and lets you disconnect them individually.

For Mosh, choose **Mosh** in the host's connection settings. The remote needs
`mosh-server` and a reachable UDP port; Termish offers guided installation when
the server is missing. Use a startup command such as `tmux new -A -s main` when
you want terminal programs to survive client disconnects.

## Why Termish?

| Capability | What you can do |
| --- | --- |
| **Host list and sessions** | Keep direct SSH, Mosh, and ProxyJump bastion hosts in one place, or batch-import `~/.ssh/config`. Open Terminal, Herdr, Files or remote screen, and see active sessions before you reconnect. |
| **Terminal-first Herdr workspace** | Keep the familiar terminal workflow: enter Herdr, run Codex or Pi, switch workspaces and inspect live task output. Termish starts Herdr through SSH or Mosh and can guide its remote installation. |
| **Remote screen** | View the remote desktop in a floating window or full screen with an unobstructed floating capsule and control center. Use touch, trackpad mode (long-press window drag, two-finger right-click, Mac three-finger gestures), a virtual mouse, a Mac shortcut grid, display switching, sharp-text mode (`HD+`), two-way clipboard sync, and one-tap file upload to Desktop. |
| **Mobile development loop** | Give an agent a task, search full scrollback, view inline images (iTerm2 OSC 1337 & Kitty Graphics), tap URLs or remote file paths to jump straight into SFTP, forward local SSH ports (auto-forwarding `localhost:<port>` links), and receive background completion notifications (`OSC 9` / `OSC 777` / `BEL`). |
| **SSH + Mosh sessions** | Open multiple terminal tabs (with side-by-side split view on wide/landscape screens) and run tmux, vim, htop or any TUI. Mosh supports network roaming and local echo prediction for typing over slower connections. |
| **Files and input built for phones** | Upload, download, search and organize files through SFTP; preview images including SVG, and stream videos with native playback controls and seeking. Use a CTRL / ALT / ESC toolbar, touch gestures and Chinese IME support in the terminal. |
| **Your hosts, your credentials** | Connect directly to your servers. Store saved secrets with Android Keystore or iOS Keychain. No Termish account, telemetry or hosted relay is required. |

Also included: Chinese and English UI, light and dark themes, terminal palettes and quick commands.

## How the main workflow works

Termish connects your phone directly to the development machine over SSH or
Mosh. Begin in the **Hosts** list, then take the primary path:
**Termish → Herdr → Codex**. Herdr and the coding tool run on the remote
machine, while the phone provides the terminal, input, file transfer and a
remote-screen view. A missing Herdr installation can be prepared from the app.
No Termish relay or account sits in the connection.

Remote screen uses a versioned companion service in the computer's graphical
session, installed from the app and accessed over SSH. Its standalone source,
configuration and diagnostics are documented in the [screen service guide](docs/screen-service.md).
macOS uses a Python session relay with native ScreenCaptureKit/CoreGraphics capture
and VideoToolbox encoding. Authenticated sessions wake the display and hold temporary
power assertions; disconnecting releases them. macOS recording consent is required,
and a stable signing certificate preserves the Helper's identity across updates.
Linux uses precompiled Rust services for X11 or Wayland on arm64 and x86_64;
the computer needs no Rust compiler.
Linux provides session controls through a tray menu and an application-list
management window (including GNOME without tray support). It probes NVENC, QSV and
VAAPI encoders and falls back to software encoding if hardware is unavailable or fails.
Lock-screen capture and control remain subject to the desktop's security policy.

## Privacy and connection behavior

- **Direct connection:** Termish checks SSH host keys and stores saved credentials
  using platform security facilities.
- **Optional services:** configured speech-recognition services receive
  the content required for that feature and may charge for usage.
- **Background limits:** iOS suspends the app in the background; some Android
  devices also restrict background connections. Termish reconnects on return.
  Use tmux or Mosh for terminal continuity.

[Privacy policy](docs/appstore/privacy-policy.md) · [Report a security issue](SECURITY.md)

## Build & Test

For Android, install JDK 17, the Android SDK and Rust via rustup, then set `ANDROID_HOME` or the
SDK path in `local.properties`:

```bash
git clone https://github.com/ttermish/termish.git
cd termish
./gradlew :composeApp:assembleDebug
```

Debug builds do not need release signing keys. See [Contributing](CONTRIBUTING.md)
for unit and integration tests, iOS builds, and development conventions.

## Project and documentation

| Component | Source / guide |
| --- | --- |
| Mobile app | [Shared UI and platform code](composeApp/src) · [Architecture](docs/architecture.md) |
| Terminal and input | [Terminal emulator](docs/terminal-emulator.md) · [Input pipeline](docs/input-pipeline.md) |
| Connections and files | [SSH](docs/ssh-transport.md) · [Mosh](docs/mosh.md) · [SFTP](docs/sftp.md) |
| Cryptography | [Implementation and threat model](composeApp/src/commonMain/kotlin/dev/termish/crypto/README.md) |
| Website | [termish.dev](https://termish.dev) · [Website repository](https://github.com/ttermish/termish-website) |

Built with Kotlin and Compose Multiplatform, a pure-Kotlin terminal and Mosh
client, sshj on Android, and libssh2 on iOS.

## Contributing and support

Bug reports, documentation improvements and pull requests are welcome in English
or Chinese. Read the [contribution guide](CONTRIBUTING.md) and
[code of conduct](CODE_OF_CONDUCT.md).

[Report a bug or request a feature](https://github.com/ttermish/termish/issues) ·
[Changelog](CHANGELOG.md) · [Contact](mailto:ttermish@gmail.com)

## License

Termish's original source code and documentation are available under the
[MIT License](LICENSE). Third-party components and bundled fonts retain their
own licenses; see [NOTICE](NOTICE) and [LICENSES](LICENSES/).

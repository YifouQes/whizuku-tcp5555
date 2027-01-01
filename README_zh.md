# Whizuku · TCP 5555

[English](README.md) | [中文](README_zh.md)

面向 Wear OS 的 Whizuku 分支，参考 [Shevery](https://github.com/HmnDev-Tech/shevery) 增加了可选、持久化的 **TCP 5555 调试**模式，保留 Whizuku 原有的 Jetpack Compose + Wear Material 3 手表优先界面。

Whizuku 是一个第三方 Shizuku 管理器，让应用通过 root 或 ADB 启动的服务使用系统级 API。本分支在原有配对、发现与启动逻辑之上，加入一个聚焦固定端口的 ADB 模式。

## TCP 5555 模式是什么

Android 的无线调试通常会为每次会话选择变化的本地端口。本分支可以将设备上的 ADB 守护进程绑定到固定的 **5555** 端口，确认 `127.0.0.1:5555` 接受 Whizuku 保存的 ADB 密钥，并在之后通过这个已验证端点执行正常的 Whizuku ADB 启动——即使手表离线也可启动。

- **默认关闭**，设置持久化保存在 Whizuku 偏好中。
- **只支持固定端口 5555**。Shevery 的自定义端口、随机端口选项有意不移植。
- **首页不增加 TCP 卡片，也没有手动绑定/启动按钮**。入口位于 **设置 → 启动 → TCP 5555 调试**。
- **复用现有配对密钥**。ADB 路径不需要 root，但仍需正常完成 Whizuku 配对并满足无线调试前提。
- **保留原版回退**。模式关闭或固定端点不可用时，继续走 Whizuku 原有的配对、mDNS 发现和启动代码。

## 何时使用 TCP 5555

只有在以下 **两个条件同时成立** 时，本分支新增的固定端口路由才会生效：

1. 用户在 Whizuku 中开启了 **TCP 5555 模式**；
2. `127.0.0.1:5555` 正在提供 ADB 服务，并使用 Whizuku 保存的密钥完成真实握手认证。

模式关闭、5555 未绑定或该端口不接受 Whizuku 的密钥时，新逻辑不会接管，启动继续走原版 Whizuku 流程。上游原有的兼容逻辑（例如系统已配置的 ADB TCP 端口）保持不变。

## 手表上的使用步骤

1. 按原版流程配对，并通过首页的 **通过无线调试启动** 正常启动 Whizuku。
2. 打开 **设置 → 启动 → TCP 5555 调试**。
3. 开启 **TCP 5555 模式**。开关会保存偏好，并在当前存在可用本机 ADB 来源时自动尝试绑定一次。此操作 **不会** 通过 5555 启动 Whizuku 服务。
4. 模式开启期间，如果无线调试成功连接且 5555 尚未就绪，`TcpAutoBind` 会在后台使用刚认证成功的 ADB 会话发送 `tcpip:5555`，等待 adbd 返回，并在 5555 上重新完成一次真实 ADB 握手认证。开机 ADB 启动成功后也会调度同样的一次性自动绑定。
5. 绑定成功后保持 TCP 模式开启，回到首页点击 **通过无线调试启动**。此时 Whizuku 会通过已验证的本地 5555 端点启动服务，因此断网也能启动。自动激活路径与原版 Starter 在 TCP 已验证时也会使用同一端点。
6. 如果暂时没有可用的本机 ADB 来源，模式会保持开启，状态页说明将在之后的无线调试连接成功后自动重试绑定；原有无线流程仍然可用。在模式开启但未绑定时打开 TCP 页面，也会自动尝试一次。

TCP 页面只保留状态卡片和模式开关；点击状态卡片可以刷新状态。

## 界面与 Wear OS 适配

界面延续 Whizuku 已有的 Wear Material 3 设计，不照搬 Shevery 的手机界面：

- `WearAppTheme` + `AppScaffold` / `ScreenScaffold`。
- 支持 Mi Watch 5 / 旋转表冠的 `TransformingLazyColumn`。
- 沿用 48dp 上下内容边距、8dp 左右边距和 28dp 圆角卡片。
- 单个模式开关使用 `SwitchButton`，状态卡片沿用首页状态卡片的视觉样式。
- 所有状态检查、网络和 ADB 操作都在 IO 调度器执行，不引入周期性轮询。
- 提供英文（`values`）、简体中文（`values-zh-rCN`）与繁体中文（`values-zh-rTW`）字符串；其他语言回退到英文。

## 行为、安全与限制

- **既有调用的 ADB 传输不变。** 绑定与启动使用 Whizuku 原有的 `AdbClient` 握手和 `AdbMdns` 发现。`AdbClient` 只新增了通用的 `command(service)`（原有 `shellCommand` 委托到它），以及仅供 TCP 层使用的可选连接/读取超时；默认值 `0` 保留上游原有阻塞行为。
- **发现流程加固。** `AdbMdns` 现在串行化 NSD 解析、对公告去重，并同步启动/停止生命周期。这修复了多 ADB 端点网络下解析被丢弃（`FAILURE_ALREADY_ACTIVE`）以及先停止后启动的竞态，对上游发现和 TCP 绑定都有益。
- **串行化且避免重复发送。** 绑定操作单飞执行，并在发送 `tcpip` 前重新检查模式与取消状态。Starter 命令一旦已写出 `A_OPEN` 就绝不会重发；重试只覆盖建立连接阶段。
- **以真实认证判断成功。** 5555 上仅有一个开放 Socket 不算已绑定。切换前会先检查 5555 是否已接受 Whizuku 的密钥；否则依次尝试上次成功的 ADB 端口、系统 ADB 端口、Android 11+ 的 `_adb-tls-connect._tcp` 发现，并对每个候选在回环地址上完成真实认证。发送 `tcpip:5555` 后，还必须在 5555 上重新完成一次认证握手才算成功。
- **过期的 5555 选择不会静默落入旧路径。** 如果端点恰好在 Home 探测与 Starter 二次校验之间失效，Starter 会明确提示 TCP 5555 尚未就绪，而不会把 5555 当作普通无线端口连接。TCP 模式开启期间，Home 原有的 5555 裸端口轮询也会跳过。
- **`tcpip` 会断开旧 Socket。** adbd 切换端口时通常会重启并断开当前连接，这是正常现象；绑定协调器最多等待约十秒轮询验证，不把命令本身的返回作为最终结果。
- **首次未绑定时不打断原版启动。** 与 Shevery 在启动过程中切换端口不同，Whizuku 会先完成原有无线启动，成功后再从该会话把 adbd 迁移到 5555。正在运行的服务不会被重启，下一次启动即可使用 5555。
- **重启与 adbd 重启。** 设备重启后 adbd 可能回到动态端口。5555 未通过验证时，路由自动回退原版流程；下一次原版 ADB 启动成功后会自动重新绑定。也可以点击 TCP 状态卡片触发一次绑定尝试。
- **关闭 TCP 模式** 会立即恢复原版路由，但不会主动重启 adbd；adbd 可能继续停留在 5555 直到下次重启。通过 root 启动的服务不依赖 adbd，不会被影响。
- **开机行为。** 不改动 Whizuku 原有的开机启动逻辑，只在其 ADB 启动成功时调度同样的自动绑定。Root 开机启动仍走原版逻辑。
- **网络暴露。** 5555 上的 ADB 可在网络访问，并由 ADB 密钥认证保护。请只在可信网络使用，不需要时关闭调试。
- **厂商限制。** 本模式无法绕过厂商对无线调试或 `adb tcpip` 的限制。
- **不支持自定义端口。** 固定使用 5555；不移植 Shevery 的自定义/随机端口，也不移植其 Dhizuku/root `bindAdbTcp` 路径。

Shevery 原版实现的完整分析、移植映射与有意差异见 [`docs/shevery-tcp5555-analysis-zh.md`](docs/shevery-tcp5555-analysis-zh.md)。

## 安装

从 [GitHub Actions](https://github.com/YifouQes/whizuku-tcp5555/actions) 构建产物或带标签的 [Release](https://github.com/YifouQes/whizuku-tcp5555/releases) 下载最新的 **debug** 或 **release** APK。

没有生产 `signing.properties` 时，CI 的 release 构建使用仓库内置的临时 debug 密钥（`signing/whizuku-ci.p12`），让连续的工作流 APK 保持同一签名、可以互相覆盖更新；它 **不是** 正式发布密钥。两者均要求 Android 7.1+，主要面向 Wear OS。Debug 与 CI 签名的 APK 与官方 Whizuku/Shizuku 签名不同，切换安装前需要先卸载旧版本。

## 构建与测试

前置条件：JDK 21、Android SDK Platform 36、Build Tools 36.0.0、NDK 29.0.14206865、CMake 3.31.0+。

Shizuku API 源码已内置于 [`api/`](api)，无需初始化子模块。

```bash
./gradlew :manager:testDebugUnitTest
./gradlew :manager:assembleDebug :manager:assembleRelease
```

APK 输出在 `manager/build/outputs/apk/`。

单元测试覆盖：

- 端口合法性校验与 ADB 来源端口候选选择；
- 路由规则（`已开启 && 端点已认证`）及回退到原端口；
- 绑定协调器发送 `tcpip:5555`、等待端口就绪、命令 Socket 被断开、重试超时与已绑定短路。

## 持续集成

每次推送到 `main`、Pull Request、创建 `v*` 标签或手动触发都会运行 [`.github/workflows/app.yml`](.github/workflows/app.yml)：

1. 安装所需 Android SDK/NDK 包并运行单元测试；
2. 编译 debug 与 release APK；
3. 将两个 APK 及 SHA-256 校验文件上传为工作流产物（`whizuku-tcp5555-debug`、`whizuku-tcp5555-release`）；
4. 推送 `v*` 标签时，把两个 APK 与校验文件发布到 GitHub Release。

## 致谢与许可证

- 基于 PianoEt 的 Whizuku 与 Rikka 的 [Shizuku](https://github.com/RikkaApps/Shizuku) 项目。
- TCP 5555 模式的设计与实现参考 [Shevery](https://github.com/HmnDev-Tech/shevery)（`AdbStarter`、`AdbClient`、设置与端口切换流程）。绑定复用 Whizuku 原有 `AdbMdns` 与 `AdbClient`。
- 使用 Apache License 2.0 授权，详见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。

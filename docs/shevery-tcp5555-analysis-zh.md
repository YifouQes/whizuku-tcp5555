# Shevery TCP 5555 / 持久 TCP 模式实现分析与 Whizuku 移植对照

> 分析对象：上游 `sources/shevery/shevery-main`（下称 Shevery，行号按该 clean 快照）与工作分支 `Whizuku-TCP5555`（基于 `sources/Whizuku/Whizuku-main`，版本 `v3.6.0-wear-tcp8` / `3008`）。Whizuku 侧以类名/函数名/小节名定位，少量行号仅为写作时近似位置。
> 验证状态：本工作区已执行并通过最终的本地 JVM 单元测试与完整 APK 构建（`:manager:testDebugUnitTest :manager:assembleDebug :manager:assembleRelease`，`BUILD SUCCESSFUL`；见 3.2）；**未执行真机测试**，GitHub Actions 的远端编译结果以仓库 Actions 页面为准。
> 结论先行：Shevery 的“TCP 模式”是**无特权、借助已建立 ADB 连接发送 `tcpip:<port>` 让 adbd 改听固定 TCP 端口**的机制；`DhizukuService.bindAdbTcp` 是另一条**特权 `setprop` + 重启 adbd** 的路径。Whizuku 只移植前者中的固定 5555 方案，并且把“改端口”的时机从“启动过程中”改成了“一次原始无线启动成功之后”。

## 1. Shevery 的 TCP 5555 / 持久 TCP 模式

### 1.1 机制概览

- `TCP_MODE` 是开关；`TCP_MODE_PORT` 是目标端口，默认 `5555`，可在设置中自定义，也可在每次切换时随机化。
- 实际切换由 `AdbStarter.start()` 发起：它先连上当前已经可用的 ADB 端口（通常是无线调试端口或上一轮记录的本机端口），发送 ADB 服务 `tcpip:<targetPort>`，然后丢弃旧连接并重试连接 `127.0.0.1:<targetPort>`。`adbd` 收到 `tcpip` 后会重启自身并在目标端口监听。
- 之后连接同一个 `127.0.0.1:<targetPort>` 即可启动 Shizuku 服务；不再依赖 Android 11+ 无线调试那种会变化的 mDNS 端口。
- 这是一条**无特权路径**：它要求设备上已经存在一个“能通过 ADB 密钥认证的本地 ADB 连接”作为跳板；它不需要 Root、Dhizuku 或 `WRITE_SECURE_SETTINGS` 才能发送 `tcpip`（但启用无线调试、关闭无线调试等辅助动作仍看权限，见 1.6、1.8、1.10）。

### 1.2 偏好项（`ShizukuSettings.kt`）

`manager/src/main/java/moe/shizuku/manager/ShizukuSettings.kt`

| 键 | 默认 | 读取/写入 | 说明 |
| --- | --- | --- | --- |
| `tcp_mode` | `false` | `isTcpMode()` / `setTcpMode()`（L207-212） | `isTcpMode()` 还会 `&& EnvironmentUtils.isTcpModeSupported()`；不支持的设备即使存了 `true` 也按关闭处理 |
| `tcp_mode_port` | `5555` | `getTcpModePort()` / `setTcpModePort()`（L215-225） | 只接受 `1..65535`，越界读回默认 `5555` |
| `tcp_mode_randomize_port` | `false` | `isTcpPortRandomized()` / `setTcpPortRandomized()`（L228-233） | 下一次切换到 TCP 时随机换端口 |
| `suppress_tcp_mode_prompt` | `false` | `isTcpModePromptSuppressed()` / `setTcpModePromptSuppressed()`（L264-270） | 勾选“不再提醒”后不再弹 Home 的 TCP 提示 |
| `last_adb_port` | `-1` | `getLastAdbPort()` / `setLastAdbPort()`（L273-278） | 最近一次成功使用的 ADB 端口，供 `getLiveAdbTcpPort()`/`getActiveAdbPort()` 做候选 |

随机端口由 `randomTcpPort()` 生成：`10000 + Random().nextInt(50000)`，即 `10000..59999`（L236）。

### 1.3 运行时判定（`EnvironmentUtils.kt`）

`manager/src/main/java/moe/shizuku/manager/utils/EnvironmentUtils.kt`

- **`isTcpModeSupported()`**（L23-27）：`!UserHandleCompat.isHeadlessSystemUserMode()`。代码注释说明：唯一测试过的 HSUM 设备上 adbd 没有监听 TCP 端口，因此直接排除 headless system user 设备；它并不检查具体 OEM ROM。
- **`getAdbTcpPort()`**（L52-56）：依次读系统属性 `service.adb.tcp.port`、`persist.adb.tcp.port`，都没有则返回 `-1`。这是“系统当前配置的 ADB TCP 端口”，不是偏好里的目标端口。
- **`getLiveAdbTcpPort()`**（L58-67）：按 `configuredPort → tcpModePort → lastPort → 5555` 生成候选，过滤 `>0` 并去重，用 `isAdbPortLive()` 逐个探测，返回第一个能连上的端口，否则 `-1`。
- **`getActiveAdbPort()`**（L69-74）：先取 live TCP 端口，再回退 `getAdbTcpPort()`、`lastAdbPort`；都没有返回 `-1`。设置页开关与重启逻辑用它。
- **`isAdbPortLive(port)`**（L76-85）：对 `127.0.0.1:port` 做一次 250ms 的**裸 TCP 连接**，只证明端口在监听，不进行 ADB 认证。注意它和 Whizuku 移植里的“认证端点”不是一回事。
- **`isWifiRequired()`**（L94-99）：
  ```kotlin
  val hasTcpPort = getAdbTcpPort() > 0
  val directTcp = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
      isTelevision() || ShizukuSettings.isTcpMode()
  return !(hasTcpPort && directTcp)
  ```
  即：只有“**系统已配置 TCP 端口**且（Android < 11、电视、或 TCP 模式开启）”时才判断为不需要 Wi-Fi；否则仍按无线调试（mDNS）流程处理。

### 1.4 设置页入口与重启确认（`SettingsScreen.kt`）

`manager/src/main/java/moe/shizuku/manager/settings/SettingsScreen.kt`

设置页的 **Application 分区 → “ADB over TCP” 分组**（`settings_application_tcp`，L1400-1432，`item(key = "tcp")`）提供三个控件：TCP Mode 开关、TCP Mode Port 项（打开端口对话框）、Randomize TCP port on start 开关。三者都受 `EnvironmentUtils.isTcpModeSupported()` 控制；不支持的设备显示 `settings_tcp_mode_unavailable` 并禁用。端口对话框（L1016-1082）限定 `1..65535`，带随机化图标；确认后 `setTcpModePort(port)`，若 TCP 模式已开启且需要重启则置 `pendingTcpModeChange = true`（L1064-1068）。

关键函数（L371-397）：

- `tcpModeNeedsRestart(enabled)`：`Shizuku.pingBinder() && currentPort > 0 && (enabled ? currentPort != TCP_MODE_PORT : currentPort == TCP_MODE_PORT)`。即**只有服务正在运行、且开关/端口变化会导致当前活动端口与目标不一致时**才需要重启；关闭时仅当当前活动端口正好是 `TCP_MODE_PORT` 才提示重启。
- `applyTcpMode(enabled, restart)`：先 `ShizukuSettings.setTcpMode(enabled)` 持久化并同步本地状态；`restart=true` 时调用 `restartAdbForTcpMode()`。
- `restartAdbForTcpMode()`：取 `EnvironmentUtils.getActiveAdbPort()`，清 watchdog 的用户停止标记，用该**当前活动端口**启动 `StarterActivity`。这样 `AdbStarter.start()` 看到 TCP 模式已开且当前端口不是目标端口时，会先切到目标端口；关闭时则用当前端口重连，不会把 adbd 从 5555 移走。

开关回调（L681-687）：`onTcpModeChange` 先判断 `tcpModeNeedsRestart`，需要时只把结果存入 `pendingTcpModeChange` 并弹确认框；否则直接 `applyTcpMode(enabled)`。确认框（L984-1014）开启时正文会追加 `settings_restart_dialog_message_wifi_required`（“首次重启需要 Wi-Fi，因为必须先连上当前无线调试端口才能切到 5555”；字符串写死 5555，尽管端口可自定义）。确认后才 `applyTcpMode(enabled, restart = true)`。另外：`start_on_boot_adb` 的摘要随 `tcpMode` 切换（L1344-1355）；TCP 模式未开时开启它，会提示 `settings_start_on_boot_adb_warning_no_tcp`（L641-663）；导入备份后会重新读取三项 TCP 状态（L484-486）。

### 1.5 Home 提示与快捷 TCP 入口（`HomeActivity.kt` / `AdbDialogFragment.kt`）

- **Home prompt**（`HomeActivity.kt` L365-392）：当服务 `isRunning`、`status.uid != 0`（ADB 启动）、`isTcpModeSupported()`、`!isTcpMode()`、`!isTcpModePromptSuppressed()` 且本进程未提示过（`hasPromptedTcpDialogThisSession`，L1244）时，展示 `showTcpPromptDialog`。弹窗（L778-912）含端口输入（初始值取已保存端口或随机端口，L299-309）、随机化按钮和“不再提醒”。点 **Enable**（L849-894）：若勾选“不再提醒”，写 `setTcpModePromptSuppressed(true)` 且 `setTcpPortRandomized(false)`；否则 `setTcpPortRandomized(true)`；随后 `setTcpModePort(chosenPort)`、`setTcpMode(true)`。若 `isAdbPortLive(chosenPort)` 已为真只弹 Toast；否则取 `getActiveAdbPort()`，`>0` 则用该端口启动 `StarterActivity`，`<=0` 则提示无线 ADB 未启用。点 **Not Now** 时若勾选“不再提醒”仅写抑制标记，不改 `TCP_MODE`；点外部关闭等价于取消并处理该复选框（L781-787）。
- **旧系统快捷 TCP 回退**：`startWirelessAdb`（L1147-1172）在 Android 11+ 显示 `AdbDiscoveryDialog`；Android < 11 时取 `getActiveAdbPort()`，没有则显示 `showWadbNotEnabledDialog`（L1032-1066），其确认按钮 `home_quick_tcp`（“TCP 5555”，strings.xml L99）以 `EXTRA_PORT = AdbStarter.TCP_MODE_PORT` 启动 `StarterActivity`（当前配置的 TCP 端口，默认 5555，不保证写死 5555）。传入端口直接作为 `AdbStarter.start()` 的 `port`：若 TCP 模式开启且该端口等于目标端口，`AdbStarter` 不发 `tcpip`，只直接连接该端口；若 TCP 模式未开，也直接尝试连接该端口。`canUseWirelessAdb`（L1311-1323）在 Android < 11 上以 `isTcpMode()` 或 `isAdbPortLive(5555) || getLiveAdbTcpPort() > 0` 决定是否显示无线启动入口。
- **`AdbDiscoveryDialog`**（`AdbDialogFragment.kt` L51-97）：初始 `activePort` 在 TCP 模式开启时取 `AdbStarter.TCP_MODE_PORT`；先 `AdbArm.arm(context)`，再查 `getLiveAdbTcpPort()`；若存活且 TCP 模式开启且未提交，直接 `onStartService(livePort)`；否则用 `AdbMdns(TLS_CONNECT)` 发现无线端口并启动。
- **Home 启动时的 AdbArm 保护**（L272-283）：只有服务未运行 **且**（TCP 模式未开 或 没有 live TCP 端口）时才 `AdbArm.arm()`。注释说明：TCP 模式（5555）运行时把 `adb_wifi_enabled` 从 0 写成 1 会重启 adbd，可能断开活动会话（Issue #278）。

### 1.6 `AdbStarter.start()` 的精确流程与 `switchToTcpMode()`

`manager/src/main/java/moe/shizuku/manager/adb/AdbStarter.kt`

`DEFAULT_TCP_MODE_PORT = 5555`（L23）；`TCP_MODE_PORT` 是 getter，返回 `ShizukuSettings.getTcpModePort()`（L25-26），所以“5555”只是默认值，不是硬编码目标。

`start(host, port, context, force, listener, log)`（L28-67）通过 `AdbLaunchCoordinator` 串行化启动：

1. 进入启动块后先 `ShizukuStateMachine.onStartRequested()`；用 `PreferenceAdbKeyStore(ShizukuSettings.getPreferences())` 构造名字为 `"shevery"` 的 `AdbKey`（L41）。
2. `tcpMode = ShizukuSettings.isTcpMode()`；`targetPort = if (tcpMode) TCP_MODE_PORT else port`（L42-43）。
3. `isTargetAlreadyLive = EnvironmentUtils.isAdbPortLive(targetPort)`（L44，裸端口探测）。
4. **仅当** `tcpMode && port != targetPort && !isTargetAlreadyLive`（L45）：若 `isTcpPortRandomized()`，`targetPort = randomTcpPort()` 并写回 `TCP_MODE_PORT`（L46-49）；打日志；调用 `switchToTcp(host, port, targetPort, key)`（L50-51），从**传入的当前端口**切到目标端口。若 `port == targetPort`，不会发 `tcpip`；若目标端口已在监听，也不会重新切换。
5. `connectWithRetry(host, targetPort, key, markPossiblyDispatched)`（L55-59）：最多 8 次（`retries = 8`，L99），每次失败等待 `500ms * (attempt + 1)`（L122）；一旦 starter 命令可能已经派发（`dispatched`），不再重试，以免重启已经活着的服务（L120-121）；最后一次仍失败则抛出。连接成功后：`setLastLaunchMode(ADB)`、`setLastAdbPort(targetPort)`，并执行 `client.shellCommand(Starter.internalCommand, ...)`。
6. 正常返回后：若启动块没有进入（通常是因为已运行且非 `force`），仅 `ShizukuStateMachine.update()` 并记录 “Service is already running.”；否则如果 `tcpMode`，调用 `disableWirelessDebugging(context)`（L61-66）。

`switchToTcp(host, currentPort, targetPort, key)`（L81-92）：用 `AdbClient(host, currentPort, key)` 连接，`client.command("tcpip:$targetPort", null, checkActive, {})`；**只捕获 `IOException`**，注释说明 adbd 切到 TCP 模式时通常会先断开旧的 TCP/TLS 套接字。是否真正切换成功由后续 `connectWithRetry` 连接目标端口成功与否决定。

`switchToTcpMode(host = "127.0.0.1", currentPort, targetPort = TCP_MODE_PORT)`（L69-79）：公开的单独切换入口，使用同一个 `launches.withGate({})` 与 `switchToTcp`，不触发启动服务、也不调用 `disableWirelessDebugging`；Shevery 源码树中未见调用点。

`disableWirelessDebugging(context)`（L127-132）→ `AdbArm.disarmWifiEnabled()`（`AdbArm.kt` L109-117）：把 `adb_wifi_enabled` 写成 0；有 `WRITE_SECURE_SETTINGS` 时直接写 Global 设置，只有 Device Owner 时通过 `DevicePolicyManager.setGlobalSetting`，两者都没有则静默失败。它只关闭无线调试，不会撤销 `tcpip` 设置的端口。

### 1.7 开机、后台 Worker 与 `BootCompleteReceiver`

`manager/src/main/java/moe/shizuku/manager/worker/AdbStartWorker.kt`

- `enqueue/enqueueWithPolicy`（L55-83）：唯一工作名 `adb_start_worker`；**只有当 `EnvironmentUtils.isWifiRequired()` 为真时才加 `NetworkType.UNMETERED` 约束**；指数退避、初始 30s；Expedited 请求。注释（L62-66）说明 TCP 模式下 worker 会立即运行：adbd 已起时复用 live 端口，否则 mDNS 发现（Wi-Fi 关闭时 mDNS 快速超时并退避重试）。
- `doWork()`（L141-420）：若 binder 已存活直接成功；keyguard 锁定时最多等 30s `USER_PRESENT`，否则 `Result.retry()`（注释：Android 在锁屏时会拆掉 plain TCP adb）。随后读 `tcpPort = getAdbTcpPort()`、`useDirectTcp = !isWifiRequired()`、`liveTcpPort`（仅直连时取 `getLiveAdbTcpPort()`）；`directTcpOnly = isTelevision() || SDK < R`（L211-214）。若 `liveTcpPort <= 0` 且（`!AdbArm.canArm()` 或 非直连场景下缺少发现权限），`Result.failure()`（L216-224）。若 `liveTcpPort <= 0`，`AdbArm.arm(context, wireless = !directTcpOnly)` 后再查一次（L232-235）。端口选择（L237-246）：`directTcpOnly` 用 `tcpPort`（没有则抛 `SecurityException`）；否则若 `liveTcpPort > 0` 用它；否则进入 mDNS 发现，带 15s 发现超时、无线调试开关 ContentObserver、解锁等待等处理（L244-345），发现到无线端口后继续。代码注释明确：**配置的 TCP 端口在重启后可能是陈旧的**，此时应重新发现当前无线调试端口。最后 `AdbStarter.start("127.0.0.1", port, applicationContext)`（L357）、`Starter.waitForBinder()`；可恢复异常 `Result.retry()`（L391-420）；成功后可选择重新写入 `adb_wifi_enabled=1`（`reassertWifiFlagIfEnabled`，L448-478，仅 `ModuleSettings.isWifiReassertEnabled()` 时，用于某些 ROM 在 TCP 绑定后异步清掉该标志的情况）。
- `ShizukuReceiverStarter.startAdb`（`receiver/ShizukuReceiverStarter.kt` L37-58）：`!isWifiRequired() || AdbArm.canArm(context)` 才入队 worker。TCP 模式且系统端口存在时，即便没有 `AdbArm` 权限也可进入 worker 的直连路径。

`manager/src/main/java/moe/shizuku/manager/receiver/BootCompleteReceiver.kt`

- `syncEnabledState`（L27-34）：`start_on_boot` 或 `start_on_boot_adb` 任一开启就启用接收器组件。
- `onReceive`（L36-84）：仅主用户、且 binder 未运行；上次启动方式是 root 且 `start_on_boot` → root 启动（L56-59）。否则 `isAdbCandidate = start_on_boot_adb && (SDK >= R || getAdbTcpPort() > 0 || isTcpMode() || isTV)`（L61-66）。
- 若 `tcpPort > 0 && (isTV || isTcpMode)`，直接 `ShizukuReceiverStarter.startAdb(context)`（L69-71）；否则走 Android 12 之前的锁屏解锁处理（`handlePreSKeyguard`，L86-145）或直接 `startAdb`。也就是说，**TCP 模式打开时，只要系统端口值存在，开机路径可以不走无线发现**；若端口值不存在/陈旧，仍进入 worker 的 mDNS 回退。
- 注意：`start_on_boot_adb` 是独立开关，**只打开 TCP 模式并不会自动安排开机启动**；免 root 的 ADB 开机启动仍受 `startOnBootAdb` 及 worker 权限条件约束。

### 1.8 为什么 TCP 模式可以避免 Wi-Fi 依赖

Shevery 的“免 Wi-Fi”来自 `isWifiRequired()` 与 worker 的配合，而不是 `tcpip` 本身有网络能力：

1. `tcpip:<port>` 让 `adbd` 在该 TCP 端口上监听（Shevery 与 Whizuku 都通过 `127.0.0.1` 访问），并使系统 ADB TCP 端口配置（`getAdbTcpPort()` 读取的 `service.adb.tcp.port`/`persist.adb.tcp.port`）能指向它；此后不需要 mDNS 来“发现当前端口”。
2. 当系统端口值 `>0` 且处于 TCP 模式（或 Android < 11 / 电视）时，`isWifiRequired()` 返回 `false`：`AdbStartWorker.enqueueWithPolicy` 不再加 `UNMETERED` 约束；`doWork` 先查 `getLiveAdbTcpPort()`，命中则跳过 `AdbMdns`；`ShizukuReceiverStarter.startAdb` 的 `canArm` 前置条件对直连路径放宽；worker 的权限门在 `liveTcpPort > 0` 时被绕过。
3. 因此，在“TCP 端口已经绑定且监听仍在”的前提下，启动服务只需要本机 `127.0.0.1:5555` 连接，Wi-Fi 关闭也能工作。

**边界**：首次从无线调试切到 TCP 仍需先找到当前无线调试端口，所以重启提示写明首次需要 Wi-Fi。设备重启或 adbd 重启后，TCP 端口配置可能陈旧/不再监听；`AdbStartWorker` 此时回退到 mDNS 发现（L242-246 的注释）。另外 worker 仍要求设备解锁（锁屏期间 Android 会拆掉 plain TCP adb），所以“免 Wi-Fi”不等于“免解锁”。

### 1.9 独立的特权路径：`DhizukuService.bindAdbTcp`

`manager/src/main/java/moe/shizuku/manager/dhizuku/DhizukuService.kt`、`manager/src/main/aidl/moe/shizuku/manager/dhizuku/IDhizukuService.aidl`

- AIDL 暴露 `boolean bindAdbTcp(int port)`（AIDL L7）。
- `DhizukuService` 是 `exported="true"`、带 `com.hamondev.shevery.permission.PRIVILEGED_API` 权限的 Service（`AndroidManifest.xml` L290-294）；服务内部再通过 `isTrustedCaller()`（L37-59）限制为本进程、特权 UID（`< FIRST_APPLICATION_UID`）、设备/资料 Owner，或与我们同签名的 `com.rosan.dhizuku` 转发器。
- `bindAdbTcp(port)`（L207-223）：端口不在 `1..65535` 时回退 `5555`；执行 `runAdbTcpBindCommand(targetPort)`，再用 `waitForAdbTcpPort(targetPort)` 最多检查 10 次 × 500ms；返回 `exitCode == 0 && live`。
- 实际命令（L230-246）：`setprop service.adb.tcp.port <port>; setprop ctl.restart adbd || (stop adbd; start adbd)`，即以特权身份写 property 并重启 adbd。
- 这条路径与 1.1 的“无特权 TCP 模式”**相互独立**：它不要求已有可用的 ADB 会话，不需要无线调试或 Wi-Fi，也不走 `tcpip:` 服务；它依靠 Dhizuku/Device Owner 等高权限直接操作 adbd 生命周期和系统属性。反过来，无特权 `AdbStarter.start()` 不会使用 `setprop` 或 `ctl.restart`。
- 在本次检查的 Shevery 源码树中，**没有找到应用内的 `bindAdbTcp` 调用点**：`*.kt` 中只有 `DhizukuService` 的实现；`settings_tcp_5555_*` 一组字符串仍存在（strings.xml L669-674）但没有 Kotlin 引用。因此它当前是作为 AIDL 能力暴露给受信任外部调用方的路径，不应把它当作设置页或 Home 入口的一部分。

### 1.10 生命周期、关闭行为、失败模式与 OEM 限制

- **开关持久化**：`TCP_MODE` 写入 device-protected `SharedPreferences`（`ShizukuSettings.initialize` 使用 `createDeviceProtectedStorageContext()`），重启后仍保留；`TCP_MODE_PORT`/随机化/提示抑制/上次端口同样持久化。
- **端口不是持久承诺**：`tcpip` 设置的 `service.adb.tcp.port` 是运行时状态；重启后可能失效或被 OEM 重置。代码把重启后的配置视为可能陈旧，并在 worker 里回退 mDNS。
- **关闭开关不会把 adbd 移走**：`applyTcpMode(false)` 只写偏好。需要重启时（当前活动端口 == `TCP_MODE_PORT` 且服务在跑）`restartAdbForTcpMode()` 也只是用当前端口重新走一遍启动流程，不会发送 `tcpip` 切回别的端口，也不会执行 `usb`/`setprop`。因此 adbd 可能继续监听 5555；只是新的启动路由不再走 TCP，直到 adbd 下次重启。`start_on_boot_adb` 的提示也印证了这一点。
- **无线调试关闭失败**：`disableWirelessDebugging` 依赖 `AdbArm.disarmWifiEnabled`；没有 `WRITE_SECURE_SETTINGS` 且不是 Device Owner 时无法关闭 `adb_wifi_enabled`。
- **目标被占用/不是 ADB**：`isAdbPortLive()` 只做裸连接；若 5555 被其他监听占用，Shevery 会认为目标已 live，跳过 `tcpip`，随后 `connectWithRetry` 可能认证失败/异常。Shevery 没有为这种场景提供专用的“端口被占用”错误。
- **OEM 限制（来自源码注释与处理）**：HSUM 设备被 `isTcpModeSupported()` 排除（测试设备上 adbd 未监听 TCP）；部分 OEM 在 `tcpip` 后清掉 `adb_wifi_enabled`，worker 提供可选的 `reassertWifiFlagIfEnabled` 补救（先读、绝不写 0、等待后再写 1）；TCP 模式运行时再写 `adb_wifi_enabled 0→1` 可能重启 adbd 并断开会话（Issue #278），因此 Home 启动时若已有 live TCP 端口会跳过 `AdbArm.arm`；锁屏期间 Android 会拆掉 plain TCP adb；没有 `WRITE_SECURE_SETTINGS`/Device Owner 的安装仍可能能通过已有 ADB 会话完成 `tcpip`，但无法可靠地 arm/disarm 无线调试。
- **随机端口**：随机化只在真正需要“从其他端口切到目标端口”时发生（`AdbStarter.start` L45-49）；如果当前端口已经是目标端口，或目标端口已经 live，就不会换端口。

## 2. Whizuku-TCP5555 的映射实现

### 2.1 复用的 Whizuku 原语

| 原语 | 位置 | 在移植中的作用 |
| --- | --- | --- |
| `AdbClient` | `manager/src/main/java/moe/shizuku/manager/adb/AdbClient.kt` | 复用原有 ADB 握手（TLS/AUTH/CNXN）。**新增** `command(service, listener, onDispatched)` 与 `shellCommand(command, listener, onDispatched)` 重载；`onDispatched` 在 `A_OPEN` 已写出后触发，使调用方能禁止重复发送 starter 命令（原 2 参 API 保留并委托新重载）。另新增可选 `connectTimeoutMs`/`readTimeoutMs`（默认 `0` 保持旧调用阻塞行为），TCP 路径使用 5s/15s。 |
| `AdbMdns` | `adb/AdbMdns.kt` | **已修改，非上游原样**：NSD 解析串行化/去重、解析失败继续队列、start/stop 生命周期同步；同时服务原始发现和 TCP 绑定（见 2.2）。 |
| `AdbKey` / `PreferenceAdbKeyStore` | `adb/AdbKey.kt` | 未改。使用 `"shizuku"` 这把与正常配对共用的本地 ADB 密钥；不需要重新配对。 |
| `StarterActivity` | `starter/StarterActivity.kt` | `startAdb` 增加 TCP 分支；原始分支成功后记录 `last_adb_port` 并触发 `TcpAutoBind`；TCP 开启时拒绝未就绪的 5555（见 2.6）。 |
| `AdbStarterHelper` | `adb/AdbStarterHelper.kt` | 仅被 `WysLinkageReceiver`（`ACTION_ACTIVATE` 广播）调用；同样有 TCP 分支、成功后自动绑定，并在 TCP 开启时拒绝未就绪的 5555（返回 `false`）。 |
| `HomeActivity` / `HomeViewModel` | `home/HomeActivity.kt`、`home/HomeViewModel.kt` | Home 入口在 TCP 端点认证就绪时改传 5555；**`HomeViewModel` 已改**：TCP 模式开启时跳过对 5555 的裸连接轮询（mDNS 心跳保留）。 |
| `BootCompleteReceiver` | `receiver/BootCompleteReceiver.kt` | 保持上游开机流程；仅在原始开机 ADB 启动成功并出现 binder 后记录 `last_adb_port`，再调度 `TcpAutoBind`；没有直接走 5555 的开机路径。 |
| `TcpMode` / `TcpModeController` / `TcpAutoBind` | `adb/TcpMode.kt`、`adb/TcpModeController.kt`、`adb/TcpAutoBind.kt` | 固定端口层：常量/纯策略/结果类型、已认证端点探测与绑定、成功后的一次性自动绑定。绑定由 `Mutex` 串行化并在发送 `tcpip` 前重检模式/取消（见 2.5）。 |
| `TcpDebugActivity` / `TcpDebugViewModel` | `tcp/TcpDebugActivity.kt`、`tcp/TcpDebugViewModel.kt` | Wear 设置子页与状态机（见 2.4）。 |

### 2.2 发现层加固：`AdbMdns` 的改动（同时影响原始发现与 TCP 绑定）

`manager/src/main/java/moe/shizuku/manager/adb/AdbMdns.kt` 不再与上游相同。改动的理由与行为：

- **背景**：代码注释说明 Android 的 NSD 同一时刻只允许一个 active resolve；当网络中存在多个 `_adb-tls-connect._tcp` 服务（例如手表与局域网其他 ADB 设备）时，并发 `resolveService` 会导致 `FAILURE_ALREADY_ACTIVE`，使手表自己的端口解析被丢弃；重复公告也会造成多余解析。另外旧实现中若在 `onDiscoveryStarted` 回调前调用 `stop()`，可能在未登记注册状态时错过停止，留下已注册的 listener。
- **解析串行化、去重与 generation 防陈旧回调**：用 `lock` 保护 `running`（`@Volatile`）、`registered`、`resolving`、`resolvingName`、`generation` 和 `pendingResolutions`。`onServiceFound` 收到同名服务（正在解析或已在队列中）直接忽略；若当前已有解析，则入队；否则立即解析。`finishResolve()` 推进队列；`onResolveFailed()` **不会卡住**，而是调用 `finishResolve()` 继续下一个候选；`resolveService` 同步抛异常时也走 `finishResolve()` 并继续队列。`onServiceResolved()` 在 `finally` 中调用 `finishResolve()`，保证无论可达性检查成功与否都能出队。`stop()` 清空待解析队列、重置 `resolving`/`resolvingName` 并递增 `generation`；`onDiscoveryStartFailed()` 也复位这些状态并递增 `generation`。`resolve()` 捕获当时的 generation 传给 `ResolveListener`，`onServiceResolved()`/`onResolveFailed()`/`finishResolve()` 遇到 generation 不匹配的旧回调会直接忽略。原因是 NsdManager 可能不会为被 `stopServiceDiscovery` 取消的解析再回调（而 HomeViewModel 会周期性地 stop/start 发现），这样可避免 `resolving` 标记跨停启周期卡住队列，也避免旧回调污染新一轮状态。
- **生命周期同步**：`start()` 与 `stop()` 都在 `synchronized(lock)` 中更新 `running`：`start` 仅在尚未注册时发起发现，`stop` 依据 `registered` 决定是否调用 `stopServiceDiscovery`；`registered` 本身由发现回调在锁内维护，`discoverServices`/`stopServiceDiscovery` 的异常会被捕获并复位相应状态。`onDiscoveryStart()` 若发现已被 `stop()`（`running == false`），会立即调用 `stopServiceDiscovery(listener)` 处理“先 stop 后 onDiscoveryStarted”的竞态；`onStartDiscoveryFailed` 复位 `registered`/`running`/`resolving` 并清空队列、递增 generation；`onStopDiscoveryFailed` 也会把 `registered` 置 false。
- **影响范围**：`AdbMdns` 被 `HomeViewModel`、`BootCompleteReceiver`、`WysLinkageReceiver`、`AdbPairingService`、`HomeActivity` 的配对 view model（`TLS_PAIRING`）以及 `TcpModeController`（`TLS_CONNECT`）共同使用。因此这次加固**同时改善原始无线调试发现、配对发现和 TCP 绑定来源发现**，而不是 TCP 专用改动。`TcpModeController` 仍直接复用该 `AdbMdns`，没有自定义 mDNS 解析器或额外过滤层（它只在 Observer 中过滤 `1..65535 && != 5555`，并对每个发现端口再做 ADB 认证）。

### 2.3 范围选择与持久偏好

- **只实现固定 5555**：`TcpMode.DEFAULT_PORT = 5555`、`TcpMode.HOST = "127.0.0.1"`；没有自定义端口 UI、随机端口、端口输入框、提示抑制、`suppress_tcp_mode_prompt`、`tcp_mode_randomize_port`，也没有 Shevery 的旧系统快捷 TCP 入口。
- **持久开关**：`ShizukuSettings.TCP_MODE = "tcp_mode"`，新增 `isTcpModeEnabled()`/`setTcpModeEnabled()`，默认 `false`；没有 Shevery 的 `isTcpModeSupported()` 包装。新增 `LAST_ADB_PORT = "last_adb_port"` 及 `getLastAdbPort()/setLastAdbPort()`，作为显式/自动绑定的来源提示，同时由 boot 成功路径记录。
- **没有移植**：`isTcpModeSupported()`（headless system user 排除）、`isWifiRequired()`/`AdbStartWorker`、`AdbArm`/`disableWirelessDebugging`、`DhizukuService.bindAdbTcp`、Home 的 TCP 提示弹窗、`AdbDiscoveryDialog` 的 TCP 自动启动逻辑、随机/自定义端口，以及 Dhizuku/Device Owner 的 `setprop`/`ctl.restart` 路径。

### 2.4 设置页与 TCP 5555 调试页

- **入口**：`SettingsActivity.kt` 在 Startup 分组保留两个原有开关（Start on boot、Auto activate WADB），并新增 `TitleCard`：标题 `tcp_debug_title`（“TCP 5555 debugging”），副标题 `settings_tcp_debug_summary`；点击启动 `TcpDebugActivity`（`AndroidManifest.xml` 中 `exported="false"`）。
- **`TcpDebugActivity`**：`WearAppTheme` + `AppScaffold`/`ScreenScaffold` + `TransformingLazyColumn`（支持旋转/表冠）。页面只有标题、状态卡、`SwitchButton`、可选通知行、服务状态文字与提示文字；**没有**“Bind ADB to 5555”或“Start via 5555”按钮（与 CHANGELOG 一致）。点击状态卡调用 `viewModel::refresh`；`TcpStatusCard` 按 `busy/portOpen/enabled` 显示 `tcp_status_*` 四组标题/摘要。
- **`TcpDebugViewModel`**：
  - `startMonitoring()`：若已有绑定任务在跑则直接返回；否则取消旧的刷新任务，**先 `inspect()` 并把结果 publish 到 UI，再决定**——仅当 `enabled && !portOpen` 时才 `startBinding(cancelRefresh=false)` 发起自动绑定。这样打开已绑定页面时不会先闪 “binding”，也不会做无谓切换；没有周期性轮询。
  - `inspect()`：读取偏好；`portOpen = TcpModeController.isAdbEndpointReady()`（**认证**检查，不是裸端口）；用 `Shizuku.pingBinder()`/`getUid()` 生成服务状态；发布前 `ensureActive()`，避免旧探测覆盖新状态。
  - `refresh()`：**绑定任务进行中时直接忽略点击**，避免绑定前的探测覆盖之后更新的 bound 状态；否则取消旧刷新任务并重新 inspect。
  - `setEnabled(true)`：写偏好、清 notice、`startBinding()`；**不启动服务**。`setEnabled(false)`：取消 `bindingJob`、置空、写 `false`、清 busy/notice、`refresh()`；不重启 adbd、不改变其端口。
  - `startBinding()`：调用 `TcpModeController.ensureBound(application)`；取消时 `ensureActive()`，不发布成功通知；`Bound` 后再 inspect 一次，只有 `portOpen` 仍为真才显示 `BOUND`/`ALREADY_BOUND`，否则 `BIND_FAILED`。`Failed` 中 `NO_ADB_SOURCE`/`KEY_UNAVAILABLE` 有专用 notice，其余（含 `MODE_DISABLED`）映射为 `BIND_FAILED` 并写日志（tag `TcpDebugViewModel`）。
- 字符串在 `values/strings.xml`，简中/繁中在 `values-zh-rCN/strings.xml` 与 `values-zh-rTW/strings.xml`。

### 2.5 固定 5555 的绑定流程（`TcpModeController` / `TcpBindCoordinator` / `AdbClient`）

`manager/src/main/java/moe/shizuku/manager/adb/TcpModeController.kt`

- **串行化**：`TcpModeController` 持有 `bindMutex`；`ensureBound()` 与 `bindFromSource()` 都通过 `bindMutex.withLock` 执行，内部的绑定逻辑由 `bindFromSourceLocked()` 完成。多个触发点（TCP 页面打开、开关、原始启动后的 `TcpAutoBind`）因此不会并发发送 `tcpip`；等待锁的过程可被协程取消。
- **模式/取消重检与 `MODE_DISABLED`**：`TcpBindFailure` 新增 `MODE_DISABLED`（完整枚举：`MODE_DISABLED`、`NO_ADB_SOURCE`、`INVALID_SOURCE_PORT`、`TARGET_NOT_READY`、`PORT_IN_USE`、`KEY_UNAVAILABLE`）。`ensureBound()` 进入锁后先 `ensureActive()` 并检查 `isTcpModeEnabled()`，关闭时返回 `Failed(MODE_DISABLED)`；mDNS 等发现结束后、真正 `bindFromSourceLocked()` 前再 `ensureActive()` 并重检一次模式（期间用户可能已关闭），关闭同样返回 `MODE_DISABLED`。`bindFromSource()` 入口也做 `ensureActive()` + 模式检查。`sendTcpip()` 在连接前和连接后各检查一次模式，若已关闭则抛 `CancellationException`，**不发送 `tcpip`**。`bindFromSourceLocked()` 在 `TcpBindCoordinator` 返回 `Bound` 后、以及 `awaitAdbReady` 认证通过后也会再检查取消/模式：期间被关闭则返回 `Failed(MODE_DISABLED)`，不会报告成功。`loadKey()` 标注 `@Synchronized`，避免多个绑定路径同时构造/读取密钥。
- **已认证探测与来源**：`isPortOpen()` 是 250ms 裸连接；`isAdbEndpointReady(port, key)` 则用 `newClient(port, key).connect()` 完成 AUTH/TLS 并到达 A_CNXN 才算就绪。`shouldUseTcp5555(key)` / 无 key 重载都要求偏好开启且认证成功。`ensureBound()` 的顺序为：加载 key（失败 `KEY_UNAVAILABLE`）→ `preflightTarget()` → `findSourcePort()` → `bindFromSourceLocked()`。
  - `preflightTarget()`：5555 未开放 → 返回 null 继续找来源；5555 开放且两次认证成功 → `Bound(alreadyBound=true)`；5555 开放但认证失败（其他监听/其他密钥）→ `Failed(PORT_IN_USE)`，**不发送** `tcpip`。
  - `findSourcePort()`：候选来自 `TcpMode.sourcePortCandidates(lastAdbPort, getAdbTcpPort())`（顺序“上次端口 → 系统端口”，过滤无效端口并排除 5555，去重）；每个候选先裸探测再以 key 认证（2 次），通过后记 `last_adb_port`。若都失败，Android 11+ 做至多 2 轮 `AdbMdns` 发现（每轮 `withTimeoutOrNull` 20s；发现端口先裸探测再认证，排除 5555，并逐个在 IO 上验证，即使 mDNS 回调继续到来也不会中断已开始的验证）；通过后记 `last_adb_port`。全部失败 → `NO_ADB_SOURCE`。
  - `bindFromSourceLocked()`：先 `preflightTarget()`；随后构造 `TcpBindCoordinator(port=5555, probeAdb={ isPortOpen(it) }, sendTcpip={...})`。`TcpBindCoordinator` 默认重试预算为 **40 × 250ms（约 10s）**：目标已裸可达则短路；来源无效/等于 5555 则 `INVALID_SOURCE_PORT`；`sendTcpip` 抛出的非取消异常（如 adbd 重启断开旧套接字）被吞掉并继续轮询目标；到点仍不可达返回 `Failed(TARGET_NOT_READY, cause)`。`Bound` 之后 `bindFromSourceLocked()` 还要 `awaitAdbReady(5555, key, 20)`（约 5s）通过**认证握手**才算成功；认证失败返回 `TARGET_NOT_READY`（若期间模式已关闭则返回 `MODE_DISABLED`）。
- **starter 命令的派发安全**：`startShizukuOverTcp(key, onOutput)` 最多尝试 5 次，只重试尚未成功写出 `A_OPEN` 的失败（每次失败延时 400ms × 次数）。每次尝试用独立的 `dispatched` 标记；它通过 `AdbClient.shellCommand(command, listener, onDispatched = { dispatched = true })` 启动，而 `AdbClient.command()` 在 `write(A_OPEN, ...)` 返回后立即调用 `onDispatched`，然后才读取回复。若异常发生在 `dispatched == true` 之后，`startShizukuOverTcp` **立即重新抛出**，不会再尝试或重发 starter 命令（注释说明 native starter 会替换旧 server 进程，重复启动有害）；只有在尚未派发时才会继续下一次连接尝试。达到 5 次仍未成功则抛出最后一个异常。
- **超时参数**：TCP 路径的 `newClient()` 使用 `connectTimeoutMs = 5_000`、`readTimeoutMs = 15_000`；`AdbClient` 的默认值仍为 `0`，所以其他既有调用方的阻塞语义不变。`TcpModeController` 的裸探测 250ms，认证就绪检查 20×250ms，mDNS 单轮 20s，绑定轮询 40×250ms。

### 2.6 路由、陈旧 5555 的拒绝与回退

统一规则：**用户开启 `tcp_mode` + `127.0.0.1:5555` 用现有 key 完成认证 → 走 TCP 5555；否则走 Whizuku 原始流程（配对、mDNS、系统端口）**。

1. **Home 的“通过无线调试启动”卡片**（`HomeActivity`，`StartWirelessAdbCard` → `activeDialog = "adb_connect"`）：`LaunchedEffect(activeDialog)` 在 IO 上检查 `isTcpModeEnabled() && shouldUseTcp5555()`；为真则停止自动激活发现、启动 `starterIntent(5555)`、关闭对话框；否则恢复上游逻辑：`getAdbTcpPort() > 0` 用系统端口启动，否则启动/强制刷新 mDNS 发现并写 ADB 设置。
2. **Home 自动激活**：`LaunchedEffect(running, isAutoActivateWadbEnabled())` 在 TCP 就绪时停止发现并直接启动 `starterIntent(5555)`；否则执行上游写设置 + `homeModel.startAutoActivateDiscovery(context)`。`HomeViewModel.startPolling()` 中原本每 5s 对 `127.0.0.1:5555` 的裸探测现在带有 `!ShizukuSettings.isTcpModeEnabled()` 条件，**TCP 模式开启时不再执行**；mDNS 心跳仍保留，因此未就绪时仍能发现真实的无线端口。这个门控避免把 5555 上无关监听误当无线调试端口，也保证 TCP 模式的 5555 选择只由认证探测决定。
3. **应用启动时自动恢复**：`onCreate` 中 `!pingBinder()` 且上次启动方式为 `ADB` 时，若 TCP 偏好开启则异步探测 `shouldUseTcp5555()`；就绪且未开启自动激活时启动 `starterIntent(5555)`；未就绪则 `startAdbFromSystemPort()`（上游原始路径，只取 `getAdbTcpPort()`）。上次为 `ROOT` 时保持 root 启动，TCP 逻辑不介入。
4. **`starterIntent(port)`**：`EXTRA_IS_ROOT=false`、`EXTRA_HOST=TcpMode.HOST`、`EXTRA_PORT=port`。TCP 路径传 5555；原始路径传系统端口或 mDNS 发现端口（`HomeActivity` 的 `wadbPort` 处理器仍保留，用于记录 `last_adb_port` 并启动原始 Starter）。
5. **`StarterActivity` 的二次校验与陈旧 5555 拒绝**：进入 `startAdb` 后再次调用 `shouldUseTcp5555(key)`；为真则打印 “TCP 5555 mode: starting through the verified local endpoint...”，执行 `startShizukuOverTcp(key)` 并 `waitForService()`。若校验失败但 `isTcpModeEnabled() && port == 5555`，则**不再把 5555 当作普通无线端口**：构造 `IllegalStateException("TCP 5555 endpoint is not ready; retry Wireless debugging discovery")`，写入 starter 输出并 `postResult(error)` 后返回。只有真正的无线调试端口才继续走原始 `runAdb(port)` → `setLastAdbPort(port)` → `waitForService { TcpAutoBind.afterOriginalAdbConnected(port, key) }`。
6. **`AdbStarterHelper`**（仅 `WysLinkageReceiver` 调用）：同样先 `shouldUseTcp5555(key)`；为真走 `startShizukuOverTcp`；为假但 `isTcpModeEnabled() && port == 5555` 时记录 “TCP 5555 endpoint is not ready; refusing plain fallback connect” 并返回 `false`；其他端口才走原始 `AdbClient` 连接并 `setLastAdbPort(port)`，成功后触发自动绑定。
7. **`BootCompleteReceiver`**：保持上游开机条件与 mDNS 原始流程，仅在成功后 `setLastAdbPort(port)`、通知服务已启动，再调用 `TcpAutoBind.afterOriginalAdbConnected(port, key)`；没有 `shouldUseTcp5555` 分支，也没有直接向 5555 发起开机的代码。

**关于残留的 TOCTOU**：Home 在传 5555 前会做认证探测，`StarterActivity` 进入时又会用同一个 key 重做 `shouldUseTcp5555(key)`。如果端点恰好在这两次探测之间失效，`StarterActivity` 显示上述错误并结束，`AdbStarterHelper` 返回 `false`——**不会退化成向 5555 发起未认证的普通连接**。这只是一次正常的双探测窗口，结果是启动报错/需要重新发现，而不是不安全的回退。`HomeViewModel` 的 5555 裸轮询在 TCP 开启时已被跳过，因此也不会从该路径把无关监听传入。

### 2.7 自动绑定触发点与 `TcpAutoBind`

- **开关打开**：`TcpDebugViewModel.setEnabled(true)` → `startBinding()` → `TcpModeController.ensureBound()`；绑定本身**不启动服务**。
- **进入 TCP 5555 调试页**：`startMonitoring()` 先 inspect，再在 `enabled && !portOpen` 时后台绑定一次（已绑定则不发）；绑定进行中 `refresh()` 忽略点击。
- **原始无线启动成功后**：`StarterActivity` 的 `waitForService` 成功回调、`AdbStarterHelper` 在 `success && !usedTcp5555` 时、`BootCompleteReceiver` 的成功回调都会调用 `TcpAutoBind.afterOriginalAdbConnected(sourcePort, key)`。其中 `BootCompleteReceiver` 现在会先 `setLastAdbPort(port)` 再调度自动绑定。
- **`TcpAutoBind` 内部**：后台 IO `CoroutineScope(SupervisorJob() + Dispatchers.IO)`；若 `sourcePort == 5555` 或 TCP 关闭则直接返回；启动协程后再检查一次 TCP 关闭或 5555 已认证就绪；否则调用 `TcpModeController.bindFromSource(sourcePort, key)`（受 `bindMutex` 串行化，并会在入口/发送 `tcpip` 前重检模式）。它只写 logcat（tag `TcpAutoBind`），不弹通知、不启动服务，也不重试；失败只记录 `TcpBindResult.Failed`（含 `MODE_DISABLED`）的 reason/cause。注释明确：此步只改变本机 adbd 端口，不通过 5555 启动服务；用户之后从 Home 的正常“通过无线调试启动”入口启动（绑定成功后即可离线启动）。

### 2.8 与 Shevery 的有意行为差异

| 主题 | Shevery | Whizuku-TCP5555 |
| --- | --- | --- |
| 目标端口 | 默认 5555，可自定义、随机化；`TCP_MODE_PORT` 是 getter | 固定 5555；仅 `TcpMode.DEFAULT_PORT` |
| 首次切换时机 | TCP 模式开且当前端口不是目标、目标未 live 时，`AdbStarter.start()` **在启动过程中**先发 `tcpip` 切端口，再连接目标端口启动服务 | **不打断第一次原始无线启动**：先用传入的无线端口完成启动并出现 binder，随后 `TcpAutoBind` 在后台把 adbd 绑到 5555；本次启动仍走原端口，之后的启动才走 5555 |
| 路由就绪判定 | `isAdbPortLive()` 裸 TCP 连接 250ms；`AdbStarter` 的目标 live 判断也是裸端口 | 偏好开启 + `isAdbEndpointReady()` 用现有 key 完成认证握手（5s 连接/15s 读超时）；只开放端口不算就绪，5555 被非本密钥监听时返回 `PORT_IN_USE`；TCP 开启时 `StarterActivity`/`AdbStarterHelper` 拒绝未就绪的 5555，HomeViewModel 不做 5555 裸轮询 |
| 关闭开关 | 写偏好；若服务正跑在目标端口，会提示并走一次“以当前端口重启启动”；仍不移动 adbd | 只写偏好并取消绑定任务；从不重启 adbd、不移动其端口；路由立即回到原始流程。无自动提示框 |
| 无线调试 | 进入 TCP 模式启动块并正常返回后调用 `AdbArm.disarmWifiEnabled`（可用时关 `adb_wifi_enabled`） | **不关闭**无线调试；没有 `AdbArm`/`disarm` 代码（只在 Home/上游启用 ADB 时写 `1`） |
| 启动入口 | Home 提示弹窗、设置页开关/端口/随机化、旧系统快捷 TCP、`AdbDialogFragment`、worker、boot、`AdbStarter.switchToTcpMode` 公共方法 | 设置页 Startup → TCP 5555 调试页（开关/状态卡）；Home 的“通过无线调试启动”、自动激活、应用启动恢复、linkage 广播；无 Home 的 TCP 提示弹窗，无快捷 TCP 按钮 |
| 开机/后台 | `AdbStartWorker` 带约束自动启动；`BootCompleteReceiver` 在 TCP 模式且有系统端口时可直连；`isWifiRequired` 免 Wi-Fi 逻辑 | 无 worker、`isWifiRequired`、直连开机路径；`BootCompleteReceiver` 保持原始 mDNS 启动，只在成功后记录端口并触发自动绑定 |
| 特权路径 | 另有 `DhizukuService.bindAdbTcp`（`setprop` + `ctl.restart adbd`） | 不实现，无 Dhizuku 集成，无 `setprop`/`ctl.restart` |
| 认证 key 名 | `"shevery"` | `"shizuku"`（与 Whizuku 正常配对同一把） |
| 关闭时的“重启” | 可触发 `StarterActivity`（以当前端口重连），但 adbd 仍在 5555 | 完全无重启；偏好关闭即路由回退 |

## 3. 测试与验证清单

### 3.1 仓库已有单元测试（纯 JVM，不需要设备）

- `manager/src/test/java/moe/shizuku/manager/adb/TcpModeTest.kt`：
  - `isValidPort` 覆盖 `1..65535` 边界与 0/负数/65536；
  - `sourcePortCandidates` 覆盖顺序、去重、排除 5555、空结果；
  - `TcpRoutePolicy` 真值表（四种 enabled/ready 组合）；
  - `targetPort` 在任一条件缺失时回退原端口。
- `manager/src/test/java/moe/shizuku/manager/adb/TcpBindCoordinatorTest.kt`：
  - 目标已可达时短路（不发 `tcpip`、不等待）；
  - 发送 `tcpip` 并等待目标应答（含源/目标参数与等待次数）；
  - `sendTcpip` 抛 `IOException`（adbd 重启断套接字）但目标最终可用 → 仍成功；
  - 目标永远不可用 → `TARGET_NOT_READY` 且保留 command 异常为 cause；
  - 无异常但超时 → `TARGET_NOT_READY`、cause 为 null；
  - 无效 source（-1、0、5555、70000）→ `INVALID_SOURCE_PORT` 且不发命令。

运行方式：`./gradlew :manager:testDebugUnitTest --tests "moe.shizuku.manager.adb.TcpModeTest" --tests "moe.shizuku.manager.adb.TcpBindCoordinatorTest"`（Windows 用 `gradlew.bat`）。

### 3.2 本工作区的验证状态

最终源码已完成本地 JVM 单元测试与完整 APK 构建：`:manager:testDebugUnitTest`、`:manager:assembleDebug`、`:manager:assembleRelease` 全部通过（`build-final2.log`，`BUILD SUCCESSFUL`）。在最新代码改动（含 `AdbMdns` 的 generation 同步）之后重新执行，结果有效。**未执行真机或模拟器测试**；3.4 的清单是验收步骤，不是已观察结果。

### 3.3 建议补充的测试

- `TcpDebugViewModel` 的刷新门控：绑定进行中点击状态卡应被忽略；`startMonitoring` 先 inspect 再决定是否绑定。
- `TcpAutoBind` 的守卫（pref 关闭、sourcePort=5555、5555 已就绪）与单次触发语义。
- `TcpModeController` 的串行化/重检：并发 `ensureBound` 只发送一次 `tcpip`；关闭模式后返回 `MODE_DISABLED` 或取消，不发送 `tcpip`；`preflightTarget` 对非本密钥 5555 返回 `PORT_IN_USE`。需要把 `AdbClient`/`AdbMdns`/偏好注入或抽象后才能在纯 JVM 中覆盖。
- `startShizukuOverTcp` 的派发安全：`onDispatched` 之后读失败不得重试；未派发时可重试到 5 次。
- `AdbMdns` 的串行化/去重/失败继续队列/stop-before-start 生命周期目前没有纯 JVM 单测（依赖 Android NSD），建议用多设备网络场景或 instrumented 测试验证。

### 3.4 设备行为核对清单（未执行；仅作为验收步骤）

1. **关闭基线**：关闭 TCP 开关；设置页显示 TCP 5555 调试页、开关关闭、状态卡 “off”；Home 原有无线配对与启动流程不变。
2. **无来源时打开开关**：无可用 ADB 来源时打开开关；notice 走 `NO_ADB_SOURCE`（或绑定失败），应用不崩溃、不显示成功；偏好为 `true`；不自动启动服务。
3. **已配对且无线调试活跃时打开**：观察 `TcpModeController` 日志与 adbd 重启；刷新状态卡应显示 5555 已监听（认证通过）；若可执行 shell，可观察 `getprop service.adb.tcp.port` 为 5555。
4. **离线启动**：绑定成功后停止 Whizuku 服务、关闭 Wi-Fi，从 Home“通过无线调试启动”；`StarterActivity` 应打印 “TCP 5555 mode: starting through the verified local endpoint...”，10s 内出现 binder，不应启动新的 mDNS 发现。
5. **首次原始启动的自动绑定**：TCP 开关开启但 5555 未绑定时从 Home 正常无线启动；第一次仍用无线端口成功，随后 logcat（tag `TcpAutoBind`）出现自动绑定记录；第二次离线启动才走 5555。核对第一次启动输出不应声称 “TCP 5555 mode”。
6. **重启后的持久性**：重启设备，确认 `tcp_mode` 仍为 `true`；打开应用（上次为 ADB、未开自动激活且 5555 不就绪）应回退原始路径；成功后再次自动绑定。确认仅开启 TCP 模式不会在重启时直接经 5555 启动（`BootCompleteReceiver` 无该路径）。若满足 boot 条件（Android 13+、`WRITE_SECURE_SETTINGS`、上次 ADB 启动），验证 boot 成功后 `last_adb_port` 被记录且自动绑定被调度。
7. **自动激活 + TCP 就绪**：停止服务后 Home 自动激活应直接走 5555，不启动 `HomeViewModel` 的发现循环；TCP 开启时应看不到它对 5555 的裸轮询。
8. **陈旧 5555 的拒绝**：在 Home 已选择 5555 后、Starter 执行前使端点失效（或模拟 `shouldUseTcp5555` 失败）；`StarterActivity` 应显示 “TCP 5555 endpoint is not ready; retry Wireless debugging discovery” 错误、结束，而不是尝试普通 ADB 连接；`AdbStarterHelper` 对应返回 `false`。
9. **关闭开关 / 绑定中关闭**：服务在 5555 上运行时关闭开关，偏好变 `false`、路由回退，adbd 不被主动移动；绑定中关闭时任务取消，不显示成功 notice，若关闭发生在发送前则不会发送 `tcpip`；注意在途 socket 调用可能到超时后才返回。Root 服务不受影响。
10. **5555 被占用**：用不接受本机 ADB key 的监听占用 5555，打开开关；应看到 `PORT_IN_USE`/失败 notice，且不应向来源端口发送 `tcpip:5555`；Home 原始启动仍可用。
11. **发现层加固**：在同时广播多个 `_adb-tls-connect._tcp` 服务的网络里，手表端口仍能被解析（不因 `FAILURE_ALREADY_ACTIVE` 丢弃）；反复快速进入/退出 TCP 页（start/stop 竞态）不留下已注册的 listener；某个服务 resolve 失败后能继续解析队列中下一个服务。
12. **权限/ROM 差异**：无 `WRITE_SECURE_SETTINGS`、无 Dhizuku/Device Owner、OEM 会清 `adb_wifi_enabled` 或锁屏拆 TCP adb 的设备上，确认不会崩溃；失败时只记录日志/notice，不影响 Root 启动。

## 4. 已知限制与风险

**功能范围**

- 仅支持固定 **5555**；若 5555 被非本密钥的进程占用，无法改选其他端口，只能等待释放或关闭 TCP 模式。
- 不移植 Shevery 的自定义端口、随机化端口、Home“启用 TCP 模式?”提示、旧系统“TCP 5555”快捷按钮、`isTcpModeSupported()` 的 headless-system-user 排除逻辑。
- 不移植 `DhizukuService.bindAdbTcp`（特权 `setprop`/`ctl.restart`），也不实现 `AdbArm`/`disableWirelessDebugging`；开启 TCP 模式不会关闭无线调试，也不能在没有可用 ADB 会话时“凭空”绑定 5555（只能等下一次原始无线启动成功）。
- 没有 `AdbStartWorker`/`isWifiRequired` 的免 Wi-Fi 后台重连；`BootCompleteReceiver` 仍是上游原始 mDNS 启动逻辑，**没有直接开机到 5555 的路径**。重启后若 5555 不再监听，重新绑定依赖一次原始无线启动（或进入 TCP 页面时的 `ensureBound`，它也仍需要可用来源/mDNS）。
- README 提醒：绑定后的 ADB 在 5555 上监听并依赖 ADB key 认证；只应在可信网络使用，不需要调试时关闭。

**生命周期/持久性**

- 自动绑定只有一次机会（one-shot），没有重试循环；失败只写 logcat（页面绑定失败时才有 notice）。`TcpAutoBind` 使用进程内 `SupervisorJob + Dispatchers.IO` 作用域，进程被杀后未完成的绑定丢失，只能等下一次触发（开关、进入 TCP 页面、下一次原始启动成功）。`BootCompleteReceiver` 仍受其上游前提约束（Android 13+、`WRITE_SECURE_SETTINGS`、上次 ADB 启动）。
- 5555 监听并非由该特性持久化；`TCP_MODE` 持久化只改变路由意图。重启后若 5555 不在监听，`shouldUseTcp5555()` 失败并回退原始流程。关闭 TCP 模式不会重启/移动 adbd，5555 可能继续监听直到下次 adbd 重启；Root 启动的服务不依赖 adbd，不受影响。

**并发/取消**

- 绑定通过 `bindMutex` 串行化；模式关闭/协程取消会在 `ensureBound` 入口、发现结束后、`bindFromSource` 入口、`sendTcpip` 连接前后、协调器返回 `Bound` 后以及认证通过后被重检，`MODE_DISABLED` 会作为失败原因返回或抛出取消。**但阻塞的 socket 调用不能被立即中断**：TCP 客户端连接超时 5s、读超时 15s，裸探测 250ms，`AdbMdns` 可达性检查 2s；绑定轮询 40×250ms（约 10s），mDNS 每轮最多 20s、至多两轮。关闭开关或离开页面后，正在进行的调用最多延迟到这些有界超时返回，随后取消/模式重检会阻止后续步骤（例如已关闭时不再发送 `tcpip` 或不再发布成功通知）。
- 仍存在正常的双探测 TOCTOU 窗口：Home 传 5555 后、`StarterActivity`/`AdbStarterHelper` 二次校验前端点失效，会导致启动错误（需重新发现/重试），不会走未认证的 5555 普通连接；这是有意的安全行为，不是回退缺陷。
- `TcpDebugViewModel` 没有周期刷新；状态依赖进入页面、切换开关、点击状态卡或绑定完成时更新，外部环境变化后文字可能暂时滞后到下一次刷新。

**验证与实现观察**

- `AdbMdns` 的串行化/生命周期修复依赖 Android NSD 行为，当前没有纯 JVM 单测；现有单测也未覆盖 `MODE_DISABLED`、`bindMutex` 串行化/重检、`TcpDebugViewModel` 刷新门控、`startShizukuOverTcp` 派发安全。上述需要设备/instrumented 测试补强；本次未执行真机测试，OEM 对 `tcpip:5555` 的支持、锁屏期间 TCP adb 行为、重启后 property 是否保留等仍需按 3.4 实测。
- `TcpRoutePolicy` 纯函数被 `TcpModeTest` 覆盖，但生产路由调用的是 `TcpModeController.shouldUseTcp5555()`（含真实认证探测）；两处规则需人工保持一致，后续改动有漂移风险。
- README 说明本模式不能绕过厂商对无线调试或 `adb tcpip` 的限制；本文仅确认上述本地 JVM 单测与构建结果，真机与远端 Actions 结果需另行核对。

# Whizuku · TCP 5555

[English](README.md) | [中文](README_zh.md)

A Wear OS fork of Whizuku that adds an optional, persistent **TCP 5555 debugging** mode inspired by [Shevery](https://github.com/HmnDev-Tech/shevery).

Whizuku is a third-party Shizuku manager. It lets apps use privileged system APIs through a root- or ADB-started server. This fork keeps Whizuku's wearable-first Jetpack Compose + Wear Material 3 interface and adds a focused fixed-port ADB mode.

## What TCP 5555 mode does

Normally, Android Wireless debugging chooses a changing local port for each session. This fork can bind the on-device ADB daemon to the fixed **5555** port, verify that `127.0.0.1:5555` accepts Whizuku's stored ADB key, and later use that endpoint for normal Whizuku ADB starts — even when the watch is offline.

- **Off by default**, stored as a persistent Whizuku setting.
- **Fixed port 5555 only**. Shevery's custom/random port options are intentionally out of scope.
- **No extra Home card and no manual bind/start buttons.** The feature lives under **Settings → Startup → TCP 5555 debugging**.
- **Existing pairing key reused.** No root is required for the ADB path; normal Whizuku pairing and Wireless debugging prerequisites still apply.
- **Upstream fallback preserved.** When the mode is off or the fixed endpoint is not usable, Whizuku's original pairing, mDNS discovery and starter code run.

## When TCP 5555 is used

The new fixed-port routing is selected only when **both** conditions are true:

1. **TCP 5555 mode** is enabled in Whizuku; and
2. `127.0.0.1:5555` is serving ADB and completes an authenticated handshake with Whizuku's stored key.

If the mode is off, 5555 is not bound, or the port does not accept Whizuku's key, the fork does not take over and the original Whizuku path is used. Upstream's own legacy checks (for example a system-configured ADB TCP port) remain in place.

## On-watch workflow

1. Pair and start Whizuku with the original **Start via Wireless debugging** flow as usual.
2. Open **Settings → Startup → TCP 5555 debugging**.
3. Turn on **TCP 5555 mode**. The switch stores the preference and makes one automatic bind attempt from an available local ADB source. It does **not** launch the Whizuku service through 5555.
4. If an ADB session connects successfully while the mode is on and 5555 is not ready, `TcpAutoBind` sends `tcpip:5555` through that already authenticated session in the background, waits for adbd to return, and verifies a real authenticated handshake on 5555. A successful boot-time ADB start schedules the same one-shot attempt.
5. Once bound, keep the mode on and use **Start via Wireless debugging** on Home. Whizuku starts the service through the verified local 5555 endpoint, so this works without Wi-Fi. The automatic activation path and the original starter use the same verified endpoint.
6. If no local ADB source is available, the mode stays enabled and the status page explains that binding will be retried after a later Wireless debugging start. The original wireless flow remains usable; opening the TCP page while enabled and unbound also makes one automatic attempt.

The TCP page keeps only a status card and the mode switch. Tap the status card to refresh its state.

## UI and Wear OS adaptation

The screen follows Whizuku's existing Wear Material 3 design rather than importing Shevery's phone UI:

- `AppScaffold` / `ScreenScaffold` with `WearAppTheme`.
- `TransformingLazyColumn` with Whizuku's Mi Watch 5 / rotary scrolling behavior.
- The same 48dp top/bottom content padding, 8dp side padding and 28dp rounded cards used elsewhere.
- `SwitchButton` for the single mode toggle, with a status card that mirrors the Home status-card styling.
- All state inspection and network/ADB work runs on an IO dispatcher; there is no periodic polling loop.
- Strings are translated for English (`values`), Simplified Chinese (`values-zh-rCN`) and Traditional Chinese (`values-zh-rTW`). Other locales fall back to English.

## Behavior, safety and limitations

- **ADB transport unchanged for existing callers.** Binding and starting use Whizuku's original `AdbClient` handshake and `AdbMdns` discovery. `AdbClient` only gains an additive `command(service)` method, which `shellCommand` delegates to, plus optional connect/read timeouts used by the TCP layer. Defaults `0` preserve upstream blocking behavior.
- **Discovery hardening.** `AdbMdns` now serializes NSD resolutions, de-duplicates announcements and synchronizes its start/stop lifecycle. This fixes dropped resolutions on networks with multiple ADB endpoints (`FAILURE_ALREADY_ACTIVE`) and the stop-before-start race, benefiting both upstream discovery and TCP binding.
- **Serialized, dispatch-safe operations.** Bind attempts are single-flight and re-check the mode/cancellation before sending `tcpip`. The starter command is never re-sent once its `A_OPEN` has been written; retries cover connection setup only.
- **Real authentication decides success.** A raw open socket on 5555 is not considered bound. Before switching, 5555 must already accept Whizuku's key, otherwise the source list is tried: last successful ADB port, system ADB port, then Android 11+ `_adb-tls-connect._tcp` discovery. Every candidate is authenticated on loopback. After `tcpip:5555`, success requires a new authenticated handshake on 5555.
- **Stale 5555 selections do not fall through.** If the endpoint stops answering between Home's probe and the starter's second check, the starter reports that TCP 5555 is not ready instead of treating 5555 as an ordinary wireless port. Home's raw legacy 5555 poll is also skipped while TCP mode is enabled.
- **`tcpip` drops the old socket.** adbd commonly restarts when switching ports; a dropped command socket is expected. The bind coordinator retries verification for up to about ten seconds while the command result itself is not treated as the final verdict.
- **The first unbound start is not interrupted.** Unlike Shevery's start-time switch, Whizuku completes the original wireless start first, then moves adbd to 5555 from that working session. The running service is not restarted, and the next start can use 5555.
- **Reboots and adbd restarts.** adbd may return to a dynamic port. While 5555 is not verified, routing falls back to the original flow; after a successful original ADB start, auto-bind runs again. Tap the TCP status card to trigger one attempt manually.
- **Turning the mode off** restores original routing immediately, but does not restart adbd; adbd may stay on 5555 until its next restart. Root-started services do not depend on adbd and are untouched.
- **Boot behavior.** The existing Whizuku boot-start logic is not changed; only its successful ADB start schedules the same auto-bind call. Root boot-start continues to use upstream logic.
- **Network exposure.** ADB on port 5555 listens on the network and is protected by ADB key authentication. Use only trusted networks and disable debugging when it is not needed.
- **OEM limits.** This mode cannot bypass vendor restrictions on Wireless debugging or `adb tcpip`.
- **No custom port.** Port 5555 is fixed; custom/random ports and Shevery's Dhizuku/root `bindAdbTcp` path are not ported.

The complete analysis of Shevery's original implementation, the feature mapping, and the deliberate differences are documented in [`docs/shevery-tcp5555-analysis-zh.md`](docs/shevery-tcp5555-analysis-zh.md) (Chinese).

## Install

Download the latest **debug** or **release** APK from [GitHub Actions](https://github.com/YifouQes/whizuku-tcp5555/actions) artifacts or from a tagged [Release](https://github.com/YifouQes/whizuku-tcp5555/releases).

CI release builds use a checked-in throwaway debug keystore (`signing/whizuku-ci.p12`) when no production `signing.properties` is provided, so sequential workflow APKs share one signature and can update one another. It is **not** a production signing key. Both APKs require Android 7.1+; Wear OS is the primary target. Debug and CI-signed builds have a different signature from official Whizuku/Shizuku builds, so uninstall an existing installation before switching.

## Build and test

Prerequisites: JDK 21, Android SDK Platform 36, Build Tools 36.0.0, NDK 29.0.14206865 and CMake 3.31.0+.

The Shizuku API sources are vendored under [`api/`](api), so no submodule initialization is required.

```bash
./gradlew :manager:testDebugUnitTest
./gradlew :manager:assembleDebug :manager:assembleRelease
```

APKs are written to `manager/build/outputs/apk/`.

The unit tests cover:

- port validation and source-candidate selection;
- the routing rule (`enabled && authenticated endpoint`) and fallback target port;
- the bind coordinator's `tcpip:5555` send/wait behavior, dropped command socket, retry timeout and already-bound short circuit.

## Continuous integration

Every push to `main`, pull request, `v*` tag or manual dispatch runs [`.github/workflows/app.yml`](.github/workflows/app.yml):

1. install the required Android SDK/NDK packages and run unit tests;
2. build debug and release APKs;
3. upload both APKs with SHA-256 checksums as workflow artifacts (`whizuku-tcp5555-debug`, `whizuku-tcp5555-release`);
4. on a `v*` tag, publish both APKs and their checksum files to a GitHub Release.

## Credits and license

- Based on Whizuku by PianoEt and the [Shizuku](https://github.com/RikkaApps/Shizuku) project by Rikka.
- TCP 5555 mode design and implementation are derived from [Shevery](https://github.com/HmnDev-Tech/shevery) (`AdbStarter`, `AdbClient`, settings and port-switch flow). Binding reuses Whizuku's original `AdbMdns` and `AdbClient`.
- Licensed under the Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).

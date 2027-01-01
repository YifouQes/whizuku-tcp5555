# Changelog

## v3.6.0-wear-tcp8

### TCP 5555 debugging for Wear OS

- Added optional, persistent **TCP 5555 mode**, ported from Shevery's ADB TCP
  mode. It is disabled by default and lives under **Settings → Startup → TCP
  5555 debugging**; the Home screen keeps Whizuku's upstream cards.
- Turning **TCP 5555 mode** on makes one automatic bind attempt when a local
  ADB source is available. After a normal Wireless debugging start succeeds and
  produces a binder, the app also performs a one-shot background bind when the
  mode is on and port 5555 is not ready yet. A successful boot-time ADB start
  triggers the same attempt.
- Binding uses Whizuku's original `AdbMdns` discovery and `AdbClient`
  transport — the same components that already work for a normal Wireless
  debugging start. `AdbClient` gains an additive `command(service)` method so
  the fixed-port layer can send `tcpip:5555`; existing `shellCommand` callers
  are unchanged.
- `AdbMdns` now serializes and de-duplicates NSD resolutions, handles resolve
  failures by continuing the queue, and synchronizes its start/stop lifecycle.
  This prevents dropped resolutions on multi-device networks and the
  stop-before-start registration race for both original discovery and TCP
  binding.
- Before switching, the app checks that 5555 already answers with Whizuku's
  stored ADB key. Otherwise it authenticates local source candidates (last
  successful port, system ADB port, and Android 11+ `_adb-tls-connect._tcp`
  discovery) before sending `tcpip:5555`. Success is confirmed by a new
  end-to-end authenticated ADB handshake on 5555, not just by an open socket.
- Once the mode is on and 5555 is verified, Home's **Start via Wireless
  debugging** action, the automatic activation path, the linker and the
  original starter route through `127.0.0.1:5555`. With the service stopped,
  this start works without Wi-Fi.
- If the mode is off, 5555 is not bound, or the endpoint does not accept
  Whizuku's key, the new routing does not take over and Whizuku's original
  pairing, mDNS discovery and startup flow run. Upstream's own legacy checks
  for a configured TCP port are preserved.
- Turning **TCP 5555 mode** off restores original routing immediately but does
  not restart adbd; adbd may remain on 5555 until it next restarts. Root-started
  services do not depend on adbd and are untouched.
- TCP-only probes use optional connect/read timeouts on `AdbClient` (the
  defaults are `0`, keeping existing callers' blocking behaviour unchanged).
  This bounds work against an arbitrary non-ADB listener on port 5555.
- Bind attempts are single-flight, re-check the mode/cancellation before
  `tcpip:5555`, and add `TcpBindFailure.MODE_DISABLED`. Starter commands are
  never re-sent once `A_OPEN` was written; retries only cover connection setup.
- The TCP screen keeps only a status card and the mode switch (tap the status
  card to refresh). It uses Whizuku's Wear Material 3 components:
  `AppScaffold` / `ScreenScaffold`, `TransformingLazyColumn` with rotary
  support, 28dp rounded cards and `SwitchButton`. English, Simplified Chinese
  and Traditional Chinese strings are included.
- Added pure unit tests for port validation, source-candidate selection,
  route policy and the bind coordinator's retry/drop-socket behaviour.

### Behavior scope

- This port intentionally implements the fixed **5555** option only. Shevery's
  custom-port, random-port, quick-launch and Dhizuku `bindAdbTcp` paths are not
  included; see `docs/shevery-tcp5555-analysis-zh.md` for the full upstream
  analysis and the mapping to Whizuku.

### CI and packaging

- GitHub Actions runs unit tests, builds debug and release APKs, uploads both
  with SHA-256 checksums as workflow artifacts, and publishes them to a GitHub
  Release for `v*` tags.
- Release builds use the checked-in throwaway CI debug keystore
  (`signing/whizuku-ci.p12`) when no real `signing.properties` is present, so
  sequential CI APKs share one signature. It is not a production signing key.
- Version: `v3.6.0-wear-tcp8` (versionCode `3008`).

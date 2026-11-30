# Changelog

## v1.2.0 (2026-11-30)

- **Event-Driven Network & P2P Callbacks (`VirtualCommBridge`)**: Replaced steady-state 15s P2P polling and 30s Wi-Fi-off safety polling with `ConnectivityManager.NetworkCallback`, `WifiP2pManager` connection/state broadcasts, `WifiManager` state events, and `PadConnect` P2P state hooks. Steady-state and Wi-Fi-off Communication Sharing now incur zero periodic wakeups, while P2P upgrade and Bluetooth fallback react immediately to link changes.
- **Removed Communication Sharing Persistent Notification & Speed Meter**: Removed `VirtualDataEthService` foreground notification, periodic `TabS9-VData-Speed` polling thread, `FOREGROUND_SERVICE` / `POST_NOTIFICATIONS` manifest permissions, and the WebUI toggle (`swVpnNotif`). `VirtualDataEthService` now runs silently as a bound keep-alive service (App Relay notifications remain intact).

## v1.1.1 (2026-11-30)

- Serialize gateway changes per ETH2 socket, preserve the next phone’s pending gateway, and restore network sharing after a service rebind or native bridge restart.
- Report the active data transport in the WebUI and the sharing notification. Bluetooth becomes active once its data socket is ready.
- Bind tile-initiated mirroring to the selected phone across unlock and asynchronous device refreshes.
- Verify the supported OEM APKs during installation and the account signer before launch. Surface package manager failures and abort if a required package cannot be installed.

## v1.1.0 (2026-11-30)

### Features
- **Phone Screen Mirroring Quick Settings Tile (`ScreenMirrorTileService` + `ScreenMirrorBridge`)**:
  - Added a dedicated One UI Quick Settings tile **手机投屏** (`ScreenMirrorTileService`) with zero-polling bidirectional sync to `com.oplus.padconnect` (`com.oplus.sdp.ub.u` cast/BT/P2P state hooks).
  - Shows live connection/mirroring subtitle (`未连接手机` / phone name / `正在投屏...` / `投屏中`), starts or stops screen mirroring directly from Quick Settings (supporting seamless handoff when App Relay is active), silently collapses the One UI shade via `MirrorCollapseActivity` (`Theme.NoDisplay`) when starting mirroring, and opens 跨屏互联 on long-press.

## v1.0.1 (2026-11-29)

### Fixes
- **Quick Settings Tile -> Phone Status Sync (`VirtualCommBridge`)**:
  - Mirrored stock `PadConnect` `SettingsObserver` (`com.oplus.sdp.ub.f0`) behavior whenever Communication Sharing state changes outside `DeviceCardPreferenceFragment` (e.g. toggling via the One UI **通信共享** Quick Settings tile or phone-initiated `PhoneUsePhoneNetStatus`): publishes `PadUsePhoneNetStatus` (`"0"` / `"1"`) via `PadConnect` DataBus (`com.oplus.sdp.ra.p.e().i(...)`) and dispatches local broadcast `"bd_update_device_card_use_net"` so both the paired phone UI and PadConnect card update immediately.
  - Also syncs `PadUsePhoneNetEnableStatus` (`com.oplus.sdp.ra.p.e().h(...)`) and `"use_net_enable_status"` whenever `VCOMM_SIM_LOAD_STATE` changes on handshake/capability update/disconnect.
- **Clean VirtualData Turn-Off Sequence**:
  - On turning OFF Communication Sharing, now releases both Wi-Fi P2P (channel 1) and Bluetooth (channel 2) data channels (`msgId=210`) and sends `EVENT_ID_RECV_SLAVE_DEACTIVATE_DATA_CALL` (`msgId=206`) so the phone's `VirtualDataMaster` tears down its `CellularMonitor` network request cleanly.

## v1.0.0 (2026-11-29)

First stable release of the OPPO / OnePlus tablet interconnectivity compatibility layer for Samsung Galaxy Tab S9 Wi-Fi (`SM-X710`, One UI 7 / Android 15).

### Highlights
- **Zero-modification phone interoperability**: Works with unmodified ColorOS and OxygenOS phones, including QR pairing, direct auto-connect (Just-Works BR/EDR encryption without system Bluetooth bond clutter), BLE scan throttle guard, and multi-phone switching.
- **1080p High-Resolution Screen Mirroring**: Unlocks ColorOS `oplus.software.padconnect.high_resolution` (1080p short-edge mirroring on Tab S9's 2560x1600 display, toggleable live in WebUI between 1080p and 720p) with stock ODMF video decoding and touch-back control.
- **Native Ethernet (`eth9`) Communication Sharing (5G Network Sharing)**:
  - Pure userspace `VirtualComm` (`app:virtualcomm:1.0`) + `VirtualData` (`datashred`) control plane inside `com.oplus.padconnect`.
  - Native `IFF_TAP` (`eth9`) managed by One UI 7's `EthernetTracker`, giving apps a real `Active default network` (`NOT_VPN & NOT_METERED & INTERNET & VALIDATED`), DoT DNS, and full coexistence with third-party VPN apps.
  - Zero-polling event-driven C L2/L3 bridge (`native/tabs9_p2p_bridge.c` + `native/p2p_route.sh`) supporting both 5 GHz Wi-Fi P2P high-speed transport and automatic Bluetooth L2 TAP fallback.
  - Bound keep-alive `VirtualDataEthService` preventing Android 15 app-idle disconnect when the status notification is muted.
- **App Relay, Photo Sync & File Drag-Receive**: Bridges ColorOS Dock App Relay cues into One UI notifications, resolves `RelayManagerUtil` single-thread hang, and redirects received files to Samsung My Files / Downloads.
- **Account & Discovery Stability (`AccountStabilityCompat`)**:
  - Prevents transient `com.oplus.account` / `com.oplus.ndsf` background freezes from poisoning `NDSF` into permanent `ACCOUNT_LOGOUT` (eliminating both the false "not logged in" banner in PadConnect and dropped same-account BLE advertising digests).
  - Pins `com.oplus.ndsf` at service OOM adj with automatic `DeathRecipient` re-sync, whitelists `com.oplus.account` in `sysconfig` & `deviceidle`, and adapts `com.oplus.account`'s `BrandEnvSdk` check for Tab S9.
- **One UI Launcher Entries & Quick Settings Tile**:
  - Dedicated launcher icons for **跨屏互联** (`ConnectEntryActivity`) and **OPPO 账号** (`AccountEntryActivity`).
  - Dedicated **通信共享** Quick Settings tile (`CommShareTileService`) with zero-polling bidirectional sync to `VirtualCommBridge` (single tap to toggle sharing when connected; long press opens PadConnect).
- **Fast Offline KernelSU WebUI & One-Click Installer**:
  - Optimized `ksu_webroot/index.html` with `localStorage` instant paint, direct XML pref reads (~220 ms live probe), parallel package verification, and quick actions.
  - `build_mac_module.py` bundles all 4 OPPO user-space OEM APKs + `AccessoryFramework` priv-app + `TabS9-OplusCompat.apk` inside `TabS9-OplusBluetooth-KSU.zip` (optional `--no-oem-apks` for slim builds); `customize.sh` streams `pm install --user 0 -r -S` (skipping already-installed OEM versions), applies Doze whitelists, and removes `$MODPATH/apk` immediately so zero duplicate storage remains.
  - Organized all 5 OPPO OEM APK checksums and documentation in `oem_apks/`.

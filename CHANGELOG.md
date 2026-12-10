# Changelog

## Unreleased

### One UI「我的文件」Reverse Phone File Browsing (Loopback FTP Bridge)
- **Local Loopback FTP-to-DFS Bridge (`DfsFtpBridgeProtocol`, `DfsFtpServer`, `DfsBinderBridge`, `DfsCompat`)**:
  - Hosts a loopback-only (`127.0.0.1:2121`, ephemeral `127.0.0.1` passive data ports) RFC-959 + RFC-3659 + UTF-8 FTP server inside `com.heytap.accessory`, allowing Samsung One UI **My Files → Network Storage → FTP Server** to browse, preview, copy, upload, rename, and delete files on an unmodified ColorOS/OnePlus phone over OPPO's native DFS + Wi-Fi Direct transport.
  - Adapts `com.oplus.dfs` client startup on One UI 7 (`i7.a.h` EnhancementService bypass, `r7.a.b` SoftAP bypass, virtual `FuseFS.mount()` state + `notifyMount()`, and wildcard auto-selection of the connected same-account phone in `IDfsServiceImpl.E1`).
  - Merges `FILEOP/listSubDirs` (`a7.e`) subdirectories with `FILEOP/query2` (`MediaStore.Files`) file listings concurrently and streams reads (dynamic-sized up to `1 MB` chunks with 2-way read-ahead pipelining via `w6.c.y` StreamTransfer) and writes (`256 KB` chunks via `w6.c.M`) over zero-copy `ParcelFileDescriptor` Binder pipes with full `REST` resume support.
  - High-speed Samsung My Files optimization: adds bounded short-TTL `MetadataCache` (`3s` dir / `30s` entry / `3s` ready) in `DfsFtpServer` + `DfsBinderBridge` to eliminate Samsung `networkstoragemanager`'s N+1 per-file `MDTM`/`SIZE` remote `statfs` storm and duplicate `LIST` calls, throttles `StateMachine` keep-alive IPCs to `3s`, and enables `TCP_NODELAY` + `256 KB` loopback socket buffers.
  - Zero standby drain & WebUI toggle: binds `DfsService` lazily on first FTP command, unbinds `45s` after the last FTP session closes, and adds a live **「平板访问手机文件（本地 FTP）」** switch (`CompatPrefs.KEY_DFS_FTP_ENABLED`) in KernelSU WebUI (`ksu_webroot/index.html`) that immediately starts/stops `127.0.0.1:2121` and releases `DfsService` via `ContentObserver`.
  - Added `[9/9]` path-traversal, formatter, and real loopback TCP FTP integration tests in `tests/PropertyTests.java`, and bundled `classes.jar` in `build.py` to avoid Windows `d8.bat` command-line length limits.

### Communication Sharing Wi-Fi P2P Auto-Recovery
- **Hotspot-Off / Master Config Auto-Upgrade (`MiniProtobuf`, `VirtualCommBridge`, `P2pChannelCoordinator`)**: Decodes `Master RemoteConfigStatus` (`msgId=52`, `wifi`/`ap`/`d2d`) so turning off Personal Hotspot (`ap: true -> false`) or enabling Wi-Fi on the paired phone automatically upgrades an active Bluetooth-fallback Communication Sharing session to high-speed Wi-Fi P2P without toggling sharing.
- **Bounded P2P Retry, Pending Gateway Cache & Samsung Freecess Screen-On Recovery (`P2pChannelCoordinator`, `VirtualDataEthService`, `PadConnectVcommSync`, `CommShareTileService`)**: Fixes the dead retry guard when an initial P2P negotiation fails transiently (e.g. `-29` / stale post-teardown `DisplayDevice`), adds bounded `{6s, 12s, 25s}` retry backoff while screen-on, caches early `MasterNetworkInfo` P2P gateways until local `p2p-wlan0-0` IPv4 finishes assigning, and wakes `com.oplus.padconnect` from Samsung `FreecessController` (`LEV`) freeze via an explicit `ACTION_VCOMM_SYNC_REQ` (`FLAG_RECEIVER_FOREGROUND`) on screen-on / interactive BT traffic so Communication Sharing immediately restores Wi-Fi P2P instead of staying stuck on Bluetooth after screen-off.

### ~10x Standby Power Optimization (Zero Feature Loss)
- **Adaptive BLE Scan Power Optimizer (`BleScanThrottleGuard`)**: Hooked `AccessoryFramework` peer attach/detach (`af.a.i`, actions `114`/`115`) and screen-state broadcasts to dynamically optimize `com.heytap.accessory`'s BLE scans (~86% of prior standby drain) through the existing 4-starts/31.5s throttle guard:
  - Connected & idle: downgrades background scans to `SCAN_MODE_OPPORTUNISTIC` (`0%` extra radio duty cycle, eliminating continuous neighbor-device wakeups).
  - Disconnected & screen-off: rewrites `LOW_POWER` (`5.13%`) to Samsung `SEM_SCAN_MODE_CUSTOM` (`30ms / 6000ms = 0.50%`, >10x lower radio power) while preserving hardware APCF filters.
  - Disconnected & screen-on: honors full requested fast scan for a `10s` burst on screen-on / `LOW_LATENCY` discovery, then steps down `BALANCED` (`19.9%` 3-hour stock scan) to `SEM_SCAN_MODE_CUSTOM` (`55ms / 5000ms = 1.10%`, 18x lower).
- **`com.oplus.linker` Background CPU & Exception Elimination (`AppRelayBridge`)**: Short-circuits `Oplus_HeySynergy_ApplicationRelay_00` in `ONetDbsReceiver` when App Relay is disabled on either device, and stubs ColorOS-only `AppManagerProviderUtils` (`com.oplus.appmanager.provider.db`) to eliminate recurring `SecurityException` Binder calls.
- **Screen-Aware `DfsCompat` & Faster P2P Downgrade (`DfsCompat`, `P2pChannelCoordinator`)**: Pauses tablet-side Freecess Binder keep-alive completely while screen-on (0 IPCs) and relaxes screen-off interval to `1500ms` (3x fewer IPCs); tunes phone-side HANS `SyncBinder` idle keep-alive to `2500ms`; shortens Communication Sharing screen-off Wi-Fi P2P downgrade from `180s` to `60s`.
- **Exhaustive Proof**: Added 40-state matrix verification for `BleScanThrottleGuard.computeScanPowerProfile` in `tests/PropertyTests.java` (`8/8` passing).

## v1.3.2 (2026-12-09)

### Cross-Device File Management (DFS Phase 1) & Anti-Freeze Hardening
- **Cross-Device File Management Server Mode (`DfsCompat`, `com.oplus.dfs 15.1.0`)**:
  - Enabled phone-to-tablet file browsing, reading, and writing on One UI 7 without ColorOS system `OplusStorageManager`, `OplusWifiManager`, or `/mnt/dfs` FUSE daemon dependencies; stubbed `FuseFS` JNI entry points safely (preserving Java `setLastModified` timestamps for `native_utimes`) and ensured clean BT disconnect teardown without zombie processes.
  - Added `com.oplus.dfs` to `LinkerCompat`, `scope.list`, `sysconfig` Doze whitelist, and `build_mac_module.py` optional OEM APK packaging (`DFS_15.1.0.apk`).
- **Dual-Side Anti-Freeze Keep-Alive (`DfsCompat`)**:
  - **Tablet-side (One UI Freecess)**: Added an `AccessoryFramework`-hosted `IDeathCallback.getAppName` synchronous Binder keep-alive (500 ms, auto-stopped via `DeathRecipient`) to prevent Samsung's 5 s screen-off FreecessController from freezing `com.oplus.dfs` mid-stream.
  - **Phone-side (ColorOS 17 `OplusHansManager` LcdOn Battery Freezer)**: Fixed the recurring 12-second unplugged freeze (`StreamReceiver` 5 s pipe timeout `errorCode: 15` / `__fuse_simple_request` ANR in `com.coloros.filemanager`) on unmodified ColorOS 17 phones by adding an idle-aware 1.5 s 1-byte channel-120 wake frame on active Wi-Fi P2P / LAN transports (`OafCommonChannelTransport`). The frame crosses `com.heytap.accessory`'s synchronous `IServiceChannelCallback` Binder to trigger HANS `SyncBinder` unfreeze, is serialized against normal sends, is cleanly discarded by `ICDF.PacketAssemble` (length <= 8) with zero protocol or idle-disconnect side effects, and stops immediately on transport close.

### Communication Sharing, WebUI & Reliability
- **Communication Sharing & Tile / Network Status**:
  - Fixed Communication Sharing Quick Settings tile toggling, screen-on state propagation in DMTP capabilities & `SlaveConfigStatus`, live `MasterNetworkInfo` MTU/DNS refresh, and post-cast P2P idle handling.
  - Added live **IPv6 Dual-Stack** WebUI toggle (`CompatPrefs.KEY_SHARE_IPV6`) persisted via non-exported `WebUiPreferenceReceiver` and propagated immediately to active sharing sessions.
- **KernelSU WebUI Performance & Live Status (`ksu_webroot/index.html`)**:
  - Improved WebUI opening responsiveness and live Communication Sharing network status visibility.
- **Native Bridge, Routing & Verification**:
  - Hardened IPv4/IPv6 validation parity, packet translation, routing rollback, and `VirtualDataEthService` lifecycle.
  - Added formal BFS & property-based test suites (`tests/PropertyTests.java`, `tests/prop_bridge.c`, `tests/test_properties.py`) covering `GatewayCommands`, `MiniProtobuf`, `VirtualCommProtocol`, `CompatSupport`/`CompatPrefs`, `BtTapBridge`, `HookLookup`, `DfsCompat` peer keep-alive invariants, native bridge packet/L2 logic, and shell routing/installer security.

## v1.3.1 (2026-11-30)

### Native Bridge Modularization & IPv6 Hardening
- **Modularized Native C Bridge**: Split `native/tabs9_p2p_bridge.c` into `native/bridge_internal.h`, `native/bridge_packet.c` (checksums, IPv4/IPv6 translation, extension headers, ICMPv6 PMTUD), `native/bridge_l2.c` (ARP, DHCP, ICMPv4, NDP), and `native/tabs9_p2p_bridge.c` (TUN/TAP, auth, session loop). Updated `build_mac_module.py` to compile all 3 C sources automatically and track header/source staleness.
- **Stateless Multi-Address IPv6 Prefix Translation**: Replaced single-slot `client_ip6` tracking with stateless 1:1 prefix mapping (`fd59:7ab9:1::<IID>` <-> `fd59:7ab9::<IID>`) and updated `p2p_route.sh` incoming IPv6 policy rule to `fd59:7ab9::/64`, supporting simultaneous Android temporary & stable-privacy SLAAC addresses without overwrite collisions.
- **Periodic Unsolicited RA Refresh**: Added a `timerfd` armed exclusively while IPv6 is active (`600s` interval, `1800s` router lifetime; zero wakeups when IPv6 is inactive) so long-running IPv6 sessions never expire.
- **IPv6 Extension Headers & ICMPv6 Error (PMTUD) Rewrite**: Walk Hop-by-Hop (`0`), Routing (`43`), Fragment (`44`), AH (`51`), and Destination Options (`60`) before updating L4 checksums (skipping trailing fragments), and rewrite embedded inner IPv6 headers + outer checksums on ICMPv6 error packets (`type < 128`, e.g., Packet Too Big).
- **RA Withdrawal on Route Failure**: Unconditionally send a `router_lifetime=0` RA and disarm the RA timer whenever a `SET_P2P` request fails or drops IPv6 while IPv6 was previously active.
- **RFC 8200 / RFC 4861 & Socket I/O Hardening**: Clamped minimum bridge MTU to `1280` (both C and `VirtualDataEthService`), enforced RFC 4861 NDP Hop Limit (`255`), Code (`0`), and ICMPv6 checksum validation, and added a 5s `SO_SNDTIMEO` on the Unix control socket.
- **Expanded Regression Tests**: Added multi-address IPv6, extension header/fragment, ICMPv6 Packet Too Big, RFC 4861 NDP rejection, MTU clamping, and failed-route RA-withdrawal assertions to `tests/bridge_session.c`.

## v1.3.0 (2026-11-30)

### Features & Architecture
- **Screen-Off Wi-Fi P2P Power-Saving Downgrade (`P2pChannelCoordinator`)**: After 3 minutes of screen-off while Communication Sharing is active (and no Screen Mirroring or App Relay session is running), automatically releases the Wi-Fi Direct group and seamlessly downgrades to the low-power Bluetooth RFCOMM channel so `eth9` stays connected with minimal standby drain; restores Wi-Fi P2P immediately upon screen-on.
- **IPv6 Dual-Stack Communication Sharing (`tabs9_p2p_bridge.c`, `p2p_route.sh`, `VirtualDataEthService`, `P2pChannelCoordinator`)**:
  - Added full IPv6 NDP (Router Solicitation/Advertisement with RDNSS & MTU, Neighbor Solicitation/Advertisement) and ULA `fd59:7ab9:1::/64` <-> `vdata0` `fd59:7ab9::2` translation with incremental TCP/UDP/ICMPv6 checksum updates in `native/tabs9_p2p_bridge.c`.
  - Added transactional IPv6 policy routing (`table 250`) and `ip6tables` NAT66 masquerade in `native/p2p_route.sh`, enabled only when the upstream P2P interface holds a global IPv6 address (gracefully falling back to IPv4-only without Happy Eyeballs stalls, and withdrawing the RA with `router_lifetime=0` on P2P clear/drop).
  - Wired IPv6 DNS (`handshake[16..31]`), 80-byte `ETH_MSG_SET_P2P` (`gw4 + iface + gw6`), and `SlaveMasterIpv6Sync` (`msgId=209`) into the Java bridge.
- **Modularized `VirtualCommBridge`**: Split the 1,400-line monolith into cohesive package-private components: `VirtualCommBridge` (OAF + DMTP/DcPackage/datashred protocol & ETH service lifecycle), `PadConnectVcommSync` (Settings/DataBus/UI & QS tile sync), and `P2pChannelCoordinator` (P2P transport, network callbacks & screen-off downgrade).
- **Cross-Platform Windows & Linux Build Tooling (`build.py`, `build_mac_module.py`, `module/stubs/`)**:
  - Auto-detects `ANDROID_HOME` / `ANDROID_SDK_ROOT`, `JAVA_HOME`, `ANDROID_NDK_HOME`, latest `build-tools` (35+), and OS-appropriate executable extensions on both Windows and Linux.
  - Added a minimal compile-only `libxposed` API 102 stub (`module/stubs/`) and `build.py --compile-only` so anyone can verify Java/DEX compilation with only a standard Android SDK.
  - Integrated automatic Android NDK compilation of `native/tabs9_p2p_bridge.c` directly into `build_mac_module.py` (`--compile-bridge` / auto-build when missing or stale).
- **Broader Samsung Compatibility & Resilient Hook Lookup (`HookLookup`, `LinkerCompat`, `customize.sh`)**:
  - Relaxed `SM-X710` / `SDK 35` hard-blocking to allow Samsung One UI 7+ (`SDK >= 35`) devices with a clear warning banner on untested models/SDKs (still rejecting `SDK < 35` and non-Samsung devices).
  - Added `HookLookup` with fast-path exact-name lookup and unique-signature fallback for obfuscated OEM methods/fields.

### Cleanup & Protocol
- Removed deprecated `ETH_MSG_STATS` (`0x04`) and unused byte counters from `native/tabs9_p2p_bridge.c`.
- Standardized module metadata (`name=OneUI - ColorOS Connect`, `author=wnotms`, `CN=OneUI-ColorOS-Connect`) and converted all Java source files to pure ASCII (`\uXXXX` escapes).
- Expanded test coverage: IPv6 NDP & rewrite tests in `tests/bridge_session.c`, IPv6 dual-stack routing/rollback tests in `tests/test_route.py`, and relaxed device/SDK validation tests in `tests/test_install.py`.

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

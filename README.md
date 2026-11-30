# OneUI - ColorOS Connect (`v1.1.1`)

将 OPPO / 一加原厂平板跨屏互联生态移植到 **Samsung Galaxy Tab S9 Wi-Fi（`SM-X710`）**（One UI 7 / Android 15，需 KernelSU 与 LSPosed）。

所有兼容层均部署在平板端，**无需对配对的 OPPO / 一加手机做任何修改**，支持未改动的 ColorOS / OxygenOS 手机互联。

---

## 核心功能

- **设备发现与免扫码自动重连**：适配标准 Android GATT / RFCOMM、经典蓝牙链路加密与 MAC 缓存、Android 15 BLE 扫描限流防护，以及多设备切换支持。
- **1080p 高清手机投屏**：解锁原厂高清投屏特性，支持在 WebUI 中实时切换 1080p / 720p，兼容原厂视频解码与触控反控。
- **原生以太网通信共享（5G 网络共享）**：
  - 在平板端完整实现 `VirtualComm` 与 `VirtualData` 控制面，并结合原生 `IFF_TAP` 接入系统以太网框架，使系统与应用识别为真实默认网络，可与第三方 VPN 共存。
  - 优先使用 5 GHz Wi-Fi P2P 高速数据转发（事件驱动原生 C 网桥，零轮询低功耗），无 P2P 时自动回落至蓝牙 L2 通道。
- **应用接力、照片同步与文件接收**：支持将手机端应用接力转为 One UI 通知，文件接收完成后自动跳转系统文件管理。
- **账号状态与后台稳定**：修复后台休眠或瞬时 IPC 异常导致的假登出与广播异常，适配 OPPO 账号在三星设备上的环境校验。
- **桌面入口、快捷设置磁贴与离线 WebUI**：
  - 桌面图标：**「跨屏互联」** 与 **「OPPO 账号」**；
  - 快捷设置磁贴：**「通信共享」** 与 **「手机投屏」**，连接手机时可直接从下拉面板一键开关，长按进入跨屏互联；
  - 离线 KernelSU WebUI 管理面板，支持快速状态查看、分辨率/通知开关与日志导出。

---

## 目录结构

```text
.
├── build.py                     # 构建 LSPosed 兼容层 APK（dist/TabS9-OplusCompat.apk）
├── build_mac_module.py          # 打包 KernelSU 模块（dist/TabS9-OplusBluetooth-KSU.zip）
├── ksu_webroot/
│   └── index.html               # 离线 KernelSU WebUI 管理面板
├── module/
│   ├── AndroidManifest.xml      # 兼容层清单（入口、磁贴、服务与 Provider）
│   ├── res/                     # 图标与文案资源
│   └── src/                     # LSPosed 兼容层 Java 源码
├── native/
│   ├── tabs9_p2p_bridge.c       # 事件驱动原生 C 网桥（ETH2 TAP <-> P2P）
│   └── p2p_route.sh             # 策略路由、NAT 转发与省电白名单脚本
├── oem_apks/
│   ├── README.md                # 所需原厂组件版本与校验说明
│   └── SHA256SUMS.txt           # 原厂 APK 校验和（仓库不分发原厂 APK）
├── tests/
│   ├── bridge_session.c         # 原生网桥协议自测套件
│   └── test_route.py            # 路由脚本单元测试
├── CHANGELOG.md
├── LICENSE
└── README.md
```

---

## 所需原厂组件版本

兼容层基于 ColorOS 15 平板互联组件（参考固件：`OPD2404_15.0.0.1103(CN01) C.23`）适配，请自行提取对应原厂 APK 并放入 `oem_apks/` 目录（校验和见 [oem_apks/SHA256SUMS.txt](oem_apks/SHA256SUMS.txt)）：

| 组件 | 包名 | 版本 |
| --- | --- | --- |
| 平板互联 | `com.oplus.padconnect` | `15.10.8` |
| 设备互联服务 | `com.oplus.linker` | `15.15.11` |
| 设备快连 | `com.heytap.accessory` | `15.6.45` |
| 分布式服务 | `com.oplus.ndsf` | `15.0.10` |
| OPPO 账号 | `com.oplus.account` | `CN_9.9.401` |

---

## 构建与安装

### 1. 构建 LSPosed 兼容层 APK

需要准备 Android SDK、`libxposed-api`（API 102）以及 ColorOS `oplus-framework.jar`：

```bash
python build.py \
  --sdk <ANDROID_SDK> \
  --api <path-to>/libxposed-api-102.jar \
  --framework <path-to>/oplus-framework.jar
```

构建产物：`dist/TabS9-OplusCompat.apk`（如需指定 ODMF 依赖路径，可通过 `--odmf` 传入）。

### 2. 编译原生网桥并打包 KernelSU 模块

使用 Android NDK 编译 `tabs9_p2p_bridge`，再运行打包脚本：

```bash
<ANDROID_NDK>/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android35-clang \
  -O2 -Wall -Wextra -Werror -o native/tabs9_p2p_bridge native/tabs9_p2p_bridge.c

python build_mac_module.py
```

- 默认会校验并合入 `oem_apks/` 中的原厂 APK 与 `dist/TabS9-OplusCompat.apk`，生成一体化模块 **`dist/TabS9-OplusBluetooth-KSU.zip`**；
- 如已安装表中对应版本的原厂 APK，可附加 `--no-oem-apks` 生成精简包。刷入时会校验主用户已安装 APK 的 SHA-256。必需组件不匹配时，安装器会显示原因并终止。未安装 OPPO 账号组件时，精简包仍可用于附近互联。

### 3. 安装与启用

1. 在 **KernelSU 管理器** 中刷入 `dist/TabS9-OplusBluetooth-KSU.zip` 并重启设备（安装脚本会自动挂载系统级 `AccessoryFramework`、配置电源白名单，并将内置 APK 安装到主用户空间后清理临时目录）。
2. 重启后打开 **LSPosed 管理器**，启用 **Tab S9 · OPPO 设备互联兼容层**（已内置 `staticScope`，会自动勾选所需作用域）。
3. 打开桌面 **「OPPO 账号」** 登录账号，再通过桌面 **「跨屏互联」** 或下拉快捷面板中的 **「手机投屏」** / **「通信共享」** 磁贴开始使用。

---

## 测试

- **原生网桥自测**（使用 NDK 编译后在设备上运行）：
  ```bash
  <ANDROID_NDK>/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android35-clang \
    -O2 -Wall -Wextra -Werror -o bridge_session tests/bridge_session.c
  adb push bridge_session /data/local/tmp/
  adb shell "chmod 755 /data/local/tmp/bridge_session && /data/local/tmp/bridge_session"
  ```
- **路由脚本单元测试**（POSIX 环境）：
  ```bash
  python3 -m unittest discover -s tests -p "test_*.py" -v
  ```

---

## 已知边界与说明

- 反向剪贴板（平板 → 手机）、通话共享与短信共享不在当前移植范围内。
- 当前版本针对 Samsung Galaxy Tab S9 Android 15（One UI 7）适配；其他机型或系统大版本升级后需重新验证接口兼容性。

---

## 许可证与免责声明

- 本仓库中的原创代码与构建脚本基于 **GNU General Public License v3.0 only (`GPL-3.0-only`)** 开源，完整条款见 [LICENSE](LICENSE)。
- **第三方与商标声明**：`OPPO`、`OnePlus`、`ColorOS`、`OxygenOS`、`Samsung`、`Galaxy`、`One UI` 等名称与商标均归各自权利人所有。本仓库**不分发**任何原厂闭源 APK 或系统镜像，仅包含兼容层源码、校验和与打包脚本。
- 本项目仅供学习研究与个人设备跨生态互通测试，按“现状（AS IS）”提供，不附带任何明示或暗示担保，因刷入模块或修改系统产生的风险由使用者自行承担。

# OneUI - ColorOS Connect (`v1.3.2`)

将 OPPO / 一加原厂平板跨屏互联生态移植到 **Samsung Galaxy Tab S9 Wi-Fi（`SM-X710`）**（已验证环境：One UI 7 / Android 15，支持其他 Samsung One UI 7+ / Android 15+ 设备尝试，需 KernelSU 与 LSPosed）。

所有兼容层均部署在平板端，**无需对配对的 OPPO / 一加手机做任何修改**，支持未改动的 ColorOS / OxygenOS 手机互联。

---

## 核心功能

- **设备发现与免扫码自动重连**：适配标准 Android GATT / RFCOMM、经典蓝牙链路加密与 MAC 缓存、Android 15 BLE 扫描限流防护与自适应低占空比省电优化（已连接时后台扫描降为 `OPPORTUNISTIC` 0% 占空比，未连接息屏降为三星 `SEM_SCAN_MODE_CUSTOM` `30ms/6000ms` 0.50% 硬件过滤扫描，亮屏 10 秒快扫后自动降档至 1.10%），以及多设备切换支持。
- **1080p 高清手机投屏**：解锁原厂高清投屏特性，支持在 WebUI 中实时切换 1080p / 720p，兼容原厂视频解码与触控反控。
- **原生以太网通信共享（5G 网络共享，IPv4 + IPv6 双栈）**：
  - 在平板端完整实现 `VirtualComm` 与 `VirtualData` 控制面，并结合原生 `IFF_TAP` 接入系统以太网框架，使系统与应用识别为真实默认网络，可与第三方 VPN 共存。
  - 优先使用 5 GHz Wi-Fi P2P 高速数据转发（事件驱动原生 C 网桥，零轮询低功耗），支持上游具备全局 IPv6 时的 `eth9` 双栈 NDP / NAT66 转发（无全局 IPv6 时自动回落纯 IPv4），无 P2P 时自动回落至蓝牙 L2 通道。
  - **息屏自动省电降级**：息屏满 60 秒且未在进行手机投屏或应用接力时，自动释放 Wi-Fi P2P 组并平滑回落至低功耗蓝牙通道保持通信共享不断连；亮屏后自动瞬间恢复 Wi-Fi P2P 高速通道。
- **跨端文件管理（双向：手机浏览平板 + 平板 One UI「我的文件」反向浏览手机）**：
  - **手机浏览 / 管理平板**：集成并适配原厂 `com.oplus.dfs`（`15.1.0`）服务端模式（`DfsCompat`），无需 ColorOS 系统级 `OplusStorageManager` / `OplusWifiManager` 或本地 `/mnt/dfs` FUSE 守护进程，即可由配对手机的文件管理直接浏览、读取与写入平板文件。
  - **平板反向浏览 / 管理手机（本地回环 FTP 桥接）**：在 `com.heytap.accessory` 内运行仅监听本机回环的 RFC-959 / RFC-3659 / UTF-8 FTP 服务（`127.0.0.1:2121`，`DfsFtpServer` + `DfsBinderBridge`），通过 `ParcelFileDescriptor` 管道零拷贝对接 `com.oplus.dfs` 客户端与 Wi-Fi Direct 高速传输。在三星 One UI **「我的文件 → 网络存储 → 添加网络存储 → FTP 服务器」** 中添加 `127.0.0.1`、端口 `2121`（匿名或任意用户名密码），即可像本地盘一样反向浏览、预览、复制、上传、重命名和删除配对手机文件；空闲时按需解绑 `DfsService`（45 秒空闲自动回收），零待机功耗。
  - **双端防冻结保活**：平板端通过 `AccessoryFramework` 的屏幕感知 AIDL 同步 Binder 保活（亮屏零调用，息屏 1.5 秒心跳）避免三星 One UI 息屏 Freecess 冻结 `com.oplus.dfs`；针对未改动的 ColorOS 17 手机（拔电亮屏 12 秒触发 `OplusHansManager` 冻结导致手机文件管理 FUSE ANR 卡死），在 Wi-Fi P2P / LAN 数据通道空闲超过 2.5 秒时自动发送 1 字节唤醒帧触发手机端 `SyncBinder` 解冻（无协议副作用且会话关闭立即停止，零后台常驻功耗）。
- **应用接力、照片同步与文件接收**：支持将手机端应用接力转为 One UI 通知，文件接收完成后自动跳转系统文件管理。
- **账号状态与后台稳定**：修复后台休眠或瞬时 IPC 异常导致的假登出与广播异常，适配 OPPO 账号在三星设备上的环境校验。
- **桌面入口、快捷设置磁贴与离线 WebUI**：
  - 桌面图标：**「跨屏互联」** 与 **「OPPO 账号」**；
  - 快捷设置磁贴：**「通信共享」** 与 **「手机投屏」**，连接手机时可直接从下拉面板一键开关，长按进入跨屏互联；
  - 离线 KernelSU WebUI 管理面板，支持快速状态查看、分辨率开关、平板访问手机文件（本地 FTP）实时开关与日志导出。“通信共享 IPv6”默认开启，由 P2P 上游决定能否启用双栈；关闭后共享仅使用 IPv4。选择会保留，当前共享会话也会更新。

---

## 目录结构

```text
.
├── build.py                     # 跨平台（Windows / Linux）构建 LSPosed 兼容层 APK
├── build_mac_module.py          # 跨平台编译原生网桥并打包 KernelSU 模块
├── ksu_webroot/
│   └── index.html               # 离线 KernelSU WebUI 管理面板
├── module/
│   ├── AndroidManifest.xml      # 兼容层清单（入口、磁贴、服务与 Provider）
│   ├── res/                     # 图标与文案资源
│   ├── src/                     # LSPosed 兼容层 Java 源码（纯 ASCII + \uXXXX）
│   └── stubs/                   # 仅编译期使用的 libxposed API 102 最小存根
├── native/
│   ├── customize.sh             # KernelSU 安装脚本（校验环境、主用户安装与清理）
│   ├── bridge_internal.h        # 原生网桥公共常量、数据结构与内部接口
│   ├── bridge_packet.c          # 校验和、IPv4/IPv6 无状态前缀改写、扩展首部与 ICMPv6 错误改写
│   ├── bridge_l2.c              # ARP、DHCP、ICMPv4 与 RFC 4861 NDP（RS/RA/NS/NA）应答
│   ├── tabs9_p2p_bridge.c       # 事件驱动原生 C 网桥主程序（TUN/TAP、鉴权与会话循环）
│   └── p2p_route.sh             # IPv4/IPv6 策略路由、NAT 转发与守护脚本
├── oem_apks/
│   ├── README.md                # 所需原厂组件版本与校验说明
│   └── SHA256SUMS.txt           # 原厂 APK 校验和（仓库不分发原厂 APK）
├── tests/
│   ├── bridge_session.c         # 原生网桥协议自测套件（ARP/DHCP/BT/P2P IPv4+IPv6）
│   ├── prop_bridge.c            # 原生网桥属性与模糊测试套件
│   ├── GatewayCommandsTest.java # 网关命令队列单元测试
│   ├── PropertyTests.java       # Java 协议、状态机与 DfsCompat 形式化/属性测试
│   ├── test_install.py          # KernelSU 安装脚本单元测试
│   ├── test_properties.py       # 路由与安装安全属性测试
│   └── test_route.py            # IPv4/IPv6 路由与回滚脚本单元测试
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
| 跨端文件管理 | `com.oplus.dfs` | `15.1.0` |

---

## 构建与安装（支持 Windows 与 Linux）

构建脚本会自动探测环境变量中的 `ANDROID_HOME` / `ANDROID_SDK_ROOT`、`JAVA_HOME`、`ANDROID_NDK_HOME`（或 SDK 内置 `ndk/`）以及最新 `build-tools`（API 35+），无需手动拼接 `.exe` / `.bat` 后缀。

### 1. 构建 LSPosed 兼容层 APK

- **仅验证 Java / DEX 编译（无需原厂依赖文件）**：
  仅需标准 Android SDK + JDK，使用内置 `module/stubs/` 即可编译验证：
  ```bash
  python3 build.py --compile-only
  # Windows 可用 python build.py --compile-only（如未设置 ANDROID_HOME 可附加 --sdk <ANDROID_SDK>）
  ```
- **完整构建 APK**：
  准备 Android SDK、`libxposed-api`（API 102，可放入 `libs/` 自动识别或通过 `--api` 指定）以及 ColorOS `oplus-framework.jar`：
  ```bash
  python3 build.py \
    --sdk <ANDROID_SDK> \
    --api <path-to>/libxposed-api-102.jar \
    --framework <path-to>/oplus-framework.jar
  ```
  构建产物：`dist/TabS9-OplusCompat.apk`（如需指定 ODMF 依赖路径，可通过 `--odmf` 传入）。

### 2. 编译原生网桥并打包 KernelSU 模块

`build_mac_module.py` 在 `native/tabs9_p2p_bridge` 缺失、落后于源码，或显式传入 `--compile-bridge` 时，会自动调用 Android NDK 交叉编译 `native/tabs9_p2p_bridge.c`（兼容 Windows 与 Linux 主机）：

```bash
python3 build_mac_module.py --compile-bridge
# 如未自动探测到 NDK，可显式传入 --ndk <ANDROID_NDK>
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
- **休眠后 IPv6 路由通告**。在设备端用 `bridge_session --suspend-ra` 启动测试，拔掉 USB 并保持息屏，随后唤醒查看结果。测试通过套接字对运行网桥，将 RA 周期缩短为 5 秒。它要求系统累计挂起至少 5 秒，且恢复后收到一份新的、校验通过的 RA。公网 IPv6 连通性需要另行通过共享接口验证。
- **路由与安装脚本单元测试**（POSIX 环境）：
  ```bash
  python3 -m unittest discover -s tests -p "test_*.py" -v
  ```
- **网关队列单元测试**：
  ```bash
  javac -d /tmp/gw_test module/src/GatewayCommands.java tests/GatewayCommandsTest.java
  java -ea -cp /tmp/gw_test local.tabs9.opluscompat.GatewayCommandsTest
  ```

---

## 已知边界与说明

- 反向剪贴板（平板 → 手机）、通话共享与短信共享不在当前移植范围内。
- 当前版本针对 Samsung Galaxy Tab S9 Android 15（One UI 7）深度验证；已放宽机型与版本硬拦截，允许其他 Samsung One UI 7+（SDK >= 35）设备伴随日志提示尝试运行（其他机型或大版本升级后仍建议自行验证接口兼容性）。

---

## 许可证与免责声明

- 本仓库中的原创代码与构建脚本基于 **GNU General Public License v3.0 only (`GPL-3.0-only`)** 开源，完整条款见 [LICENSE](LICENSE)。
- **第三方与商标声明**：`OPPO`、`OnePlus`、`ColorOS`、`OxygenOS`、`Samsung`、`Galaxy`、`One UI` 等名称与商标均归各自权利人所有。本仓库**不分发**任何原厂闭源 APK 或系统镜像，仅包含兼容层源码、校验和与打包脚本。
- 本项目仅供学习研究与个人设备跨生态互通测试，按“现状（AS IS）”提供，不附带任何明示或暗示担保，因刷入模块或修改系统产生的风险由使用者自行承担。

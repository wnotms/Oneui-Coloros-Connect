# OPPO OEM APKs (`OPD2404 C.23`)

本目录用于存放构建一体化 KernelSU 模块所需的 5 个 OPPO / 一加原厂平板互联 APK，校验和见 [SHA256SUMS.txt](SHA256SUMS.txt)：

| 文件名 | 包名 | 版本 | 说明 |
| --- | --- | --- | --- |
| `AccessoryFramework_15.6.45.apk` | `com.heytap.accessory` | `15.6.45` | 设备快连（由 `build_mac_module.py` 打包为系统模块以授予 `LOCAL_MAC_ADDRESS`） |
| `PadConnect_15.10.8.apk` | `com.oplus.padconnect` | `15.10.8` | 跨屏互联主程序 |
| `OPSynergy_15.15.11.apk` | `com.oplus.linker` | `15.15.11` | 设备互联服务（应用接力 / 协同核心） |
| `NDSF_15.0.10.apk` | `com.oplus.ndsf` | `15.0.10` | 分布式安全与同账号校验服务 |
| `OplusAccount_CN_9.9.401.apk` | `com.oplus.account` | `CN_9.9.401_2fa6ed7` | OPPO / 欢太账号组件 |
| `DFS_15.1.0.apk` | `com.oplus.dfs` | `15.1.0_3bcf1d7` | 跨端文件管理服务（第一阶段支持手机浏览/管理平板文件） |

> 注：本仓库不分发原厂闭源 APK（`.apk` 已加入 `.gitignore`），请自行从对应固件提取并核对 SHA-256。

## 打包与手动安装参考

将上述 5 个 APK 放入本目录后运行 `python build_mac_module.py`，会自动校验并打包进 `dist/TabS9-OplusBluetooth-KSU.zip`（刷入时自动安装并清理临时文件；若已安装同版本则自动跳过）。

如需手动通过 ADB 安装用户态组件：

```bash
adb install --user 0 -r oem_apks/OplusAccount_CN_9.9.401.apk
adb install --user 0 -r oem_apks/NDSF_15.0.10.apk
adb install --user 0 -r oem_apks/OPSynergy_15.15.11.apk
adb install --user 0 -r oem_apks/PadConnect_15.10.8.apk
```

"""Cross-platform (Windows & Linux) KernelSU module packager for OneUI - ColorOS Connect."""
import argparse
import hashlib
import os
from pathlib import Path
import platform
import subprocess
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile

ROOT = Path(__file__).resolve().parent
IS_WINDOWS = os.name == "nt"
MODULE_VERSION = "1.3.1"
MODULE_VERSION_CODE = "10301"

APK_SHA256 = "9a8527949a5c4eda363390403954efd85aa4eb960b044b96a7be873ccec5503c"
DEFAULT_ACC_APK = ROOT / "oem_apks" / "AccessoryFramework_15.6.45.apk"
DEFAULT_COMPAT_APK = ROOT / "dist" / "TabS9-OplusCompat.apk"
DEFAULT_OEM_DIR = ROOT / "oem_apks"

# Supported user-space OEM APKs installed into user 0.
OEM_USER_APKS = (
    ("OplusAccount_CN_9.9.401.apk", "com.oplus.account", "909401",
     "f5d80cfa43efa4d03eb9d2251cd77dfec1be5cf9c2a9aede25aca15a7394486f"),
    ("NDSF_15.0.10.apk", "com.oplus.ndsf", "1500000010",
     "2b0cd6651a928ba77dbed105aaac0e3113c421de66139a0ce13eed0249a03486"),
    ("OPSynergy_15.15.11.apk", "com.oplus.linker", "150150011",
     "8d2a6a3b31471420a9501c6d6b768f56c6f298bbfe7a17360337533e3c4ca03f"),
    ("PadConnect_15.10.8.apk", "com.oplus.padconnect", "15010008",
     "192860ff3e2a73b0e4f3a2105fc11bbe42f6378d605c84a50735cc7d813cd913"),
)


def find_ndk(explicit):
    if explicit:
        return explicit
    for key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
        val = os.environ.get(key)
        if val and Path(val).is_dir():
            return Path(val)
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(key)
        if val:
            ndk_root = Path(val) / "ndk"
            if ndk_root.is_dir():
                versions = sorted(
                    (p for p in ndk_root.iterdir() if p.is_dir()),
                    key=lambda p: tuple(int(x) if x.isdigit() else 0 for x in p.name.split(".")),
                    reverse=True,
                )
                if versions:
                    return versions[0]
    return None


def find_ndk_clang(ndk_dir):
    host = "windows-x86_64" if IS_WINDOWS else (
        "darwin-x86_64" if platform.system() == "Darwin" else "linux-x86_64"
    )
    bin_dir = ndk_dir / "toolchains" / "llvm" / "prebuilt" / host / "bin"
    suffix = ".cmd" if IS_WINDOWS else ""
    for api in (35, 34):
        clang = bin_dir / f"aarch64-linux-android{api}-clang{suffix}"
        if clang.is_file():
            return clang
    raise FileNotFoundError(f"aarch64-linux-android35-clang not found under {bin_dir}")


BRIDGE_SOURCES = (
    ROOT / "native" / "tabs9_p2p_bridge.c",
    ROOT / "native" / "bridge_packet.c",
    ROOT / "native" / "bridge_l2.c",
)
BRIDGE_HEADERS = (
    ROOT / "native" / "bridge_internal.h",
)


def compile_native_bridge(ndk_dir, srcs, dst):
    clang = find_ndk_clang(ndk_dir)
    cmd = [str(clang), "-O2", "-Wall", "-Wextra", "-Werror", "-o", str(dst), *(str(s) for s in srcs)]
    print("Compiling native bridge:", " ".join(cmd))
    subprocess.run(cmd, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", nargs="?", type=Path, default=DEFAULT_ACC_APK,
                        help="OPD2404 C.23 AccessoryFramework 15.6.45 APK")
    parser.add_argument("--compat-apk", type=Path, default=DEFAULT_COMPAT_APK,
                        help="Built TabS9-OplusCompat.apk to install into user 0 during KSU flash")
    parser.add_argument("--oem-dir", type=Path, default=DEFAULT_OEM_DIR,
                        help="Directory containing the 4 OPPO user-space APKs")
    parser.add_argument("--no-oem-apks", action="store_true",
                        help="Build slim KSU ZIP without bundling the 4 user-space OPPO OEM APKs")
    parser.add_argument("--ndk", type=Path, default=None,
                        help="Android NDK path (auto-detected from ANDROID_NDK_HOME / ANDROID_HOME)")
    parser.add_argument("--compile-bridge", action="store_true",
                        help="Force recompiling native/tabs9_p2p_bridge with Android NDK before packaging")
    args = parser.parse_args()

    bridge_bin = ROOT / "native" / "tabs9_p2p_bridge"
    newest_src_mtime = max(p.stat().st_mtime for p in (*BRIDGE_SOURCES, *BRIDGE_HEADERS))
    need_compile = args.compile_bridge or not bridge_bin.is_file() or (
        newest_src_mtime > bridge_bin.stat().st_mtime and find_ndk(args.ndk) is not None
    )
    if need_compile:
        ndk = find_ndk(args.ndk)
        if not ndk:
            if not bridge_bin.is_file():
                parser.error(f"Missing compiled bridge binary: {bridge_bin} (pass --ndk or set ANDROID_NDK_HOME)")
        else:
            compile_native_bridge(ndk, BRIDGE_SOURCES, bridge_bin)

    if not args.apk.is_file():
        parser.error(f"Missing AccessoryFramework APK: {args.apk}")
    if hashlib.sha256(args.apk.read_bytes()).hexdigest() != APK_SHA256:
        parser.error("Expected the verified OPD2404 C.23 AccessoryFramework 15.6.45 APK")
    if not args.compat_apk.is_file():
        parser.error(f"Missing compat APK: {args.compat_apk} (run build.py first)")

    bundled_oem = []
    if not args.no_oem_apks:
        for filename, pkg, vc, expected_sha in OEM_USER_APKS:
            oem_path = args.oem_dir / filename
            if not oem_path.is_file():
                parser.error(f"Missing OEM APK: {oem_path} (pass --no-oem-apks for slim build)")
            actual_sha = hashlib.sha256(oem_path.read_bytes()).hexdigest()
            if actual_sha != expected_sha:
                parser.error(f"SHA256 mismatch for {oem_path}: {actual_sha} != {expected_sha}")
            bundled_oem.append((oem_path, filename, pkg, vc))

    dist = ROOT / "dist"
    dist.mkdir(exist_ok=True)
    path = dist / "TabS9-OplusBluetooth-KSU.zip"

    # The APK digest covers both the exact supported version and its signing block.
    install_commands = []
    for filename, pkg, vc, digest in OEM_USER_APKS:
        command = f"install_user0_apk {filename} {pkg} {vc} {digest}"
        if pkg == "com.oplus.account":
            install_commands.append(command + " || optional_account_failure")
        else:
            install_commands.append(command + f' || abort "Required {pkg} v{vc} installation failed"')
    compat_digest = hashlib.sha256(args.compat_apk.read_bytes()).hexdigest()
    install_commands.append(
        f'install_user0_apk TabS9-OplusCompat.apk local.tabs9.opluscompat {MODULE_VERSION_CODE} {compat_digest}'
        ' || abort "Required Tab S9 compat APK installation failed"'
    )
    customize = (ROOT / "native" / "customize.sh").read_text(encoding="utf-8")
    customize = customize.replace("@INSTALL_PACKAGES@", "\n".join(install_commands))

    with ZipFile(path, "w", compression=ZIP_DEFLATED) as module:
        module.writestr("module.prop", f"""id=tabs9_oplus_bluetooth
name=OneUI - ColorOS Connect
version={MODULE_VERSION}
versionCode={MODULE_VERSION_CODE}
author=wnotms
description=OneUI - ColorOS Connect KSU module: mounts AccessoryFramework with LOCAL_MAC_ADDRESS, verifies and installs OPPO OEM APKs + TabS9-OplusCompat into user 0, exempts interconnectivity/account packages from Android 15+ background blocking, runs the zero-polling dual-stack vdata0 <-> Wi-Fi P2P bridge, and provides a fast KernelSU WebUI dashboard.
""")
        module.writestr("customize.sh", customize)
        route_script = ROOT / "native" / "p2p_route.sh"
        module.writestr("p2p_route.sh", route_script.read_text(encoding="utf-8"))
        module.writestr("service.sh", """#!/system/bin/sh
MODDIR="${0%/*}"
"$MODDIR/p2p_route.sh" supervise >/dev/null 2>&1 &
""")
        module.writestr("system/etc/permissions/privapp-permissions-tabs9-oplus.xml", """<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <privapp-permissions package="com.heytap.accessory">
        <permission name="android.permission.LOCAL_MAC_ADDRESS"/>
        <deny-permission name="android.permission.BLUETOOTH_PRIVILEGED"/>
        <deny-permission name="android.permission.INTERACT_ACROSS_USERS"/>
        <deny-permission name="android.permission.OVERRIDE_WIFI_CONFIG"/>
        <deny-permission name="android.permission.READ_WIFI_CREDENTIAL"/>
        <deny-permission name="android.permission.SCHEDULE_EXACT_ALARM"/>
        <deny-permission name="android.permission.TETHER_PRIVILEGED"/>
        <deny-permission name="android.permission.WRITE_SECURE_SETTINGS"/>
    </privapp-permissions>
</permissions>
""")
        module.writestr("system/etc/sysconfig/sysconfig-tabs9-oplus.xml", """<?xml version="1.0" encoding="utf-8"?>
<config>
    <allow-in-power-save package="com.heytap.accessory"/>
    <allow-in-power-save-except-idle package="com.heytap.accessory"/>
    <allow-in-data-usage-save package="com.heytap.accessory"/>
    <allow-in-power-save package="com.oplus.padconnect"/>
    <allow-in-power-save-except-idle package="com.oplus.padconnect"/>
    <allow-in-data-usage-save package="com.oplus.padconnect"/>
    <allow-in-power-save package="com.oplus.linker"/>
    <allow-in-power-save-except-idle package="com.oplus.linker"/>
    <allow-in-data-usage-save package="com.oplus.linker"/>
    <allow-in-power-save package="com.oplus.ndsf"/>
    <allow-in-power-save-except-idle package="com.oplus.ndsf"/>
    <allow-in-data-usage-save package="com.oplus.ndsf"/>
    <allow-in-power-save package="com.oplus.account"/>
    <allow-in-power-save-except-idle package="com.oplus.account"/>
    <allow-in-data-usage-save package="com.oplus.account"/>
    <allow-in-power-save package="local.tabs9.opluscompat"/>
    <allow-in-power-save-except-idle package="local.tabs9.opluscompat"/>
    <allow-in-data-usage-save package="local.tabs9.opluscompat"/>
</config>
""")
        webroot_index = ROOT / "ksu_webroot" / "index.html"
        if not webroot_index.is_file():
            parser.error(f"Missing WebUI index: {webroot_index}")
        module.write(webroot_index, "webroot/index.html", compress_type=ZIP_DEFLATED)
        if not bridge_bin.is_file():
            parser.error(f"Missing compiled bridge binary: {bridge_bin}")
        module.write(bridge_bin, "bin/tabs9_p2p_bridge", compress_type=ZIP_DEFLATED)
        for oem_path, filename, _, _ in bundled_oem:
            module.write(oem_path, f"apk/{filename}", compress_type=ZIP_STORED)
        module.write(args.compat_apk, "apk/TabS9-OplusCompat.apk", compress_type=ZIP_STORED)
        module.write(args.apk, "system/priv-app/TabS9AccessoryFramework/AccessoryFramework.apk",
                     compress_type=ZIP_STORED)

    with ZipFile(path) as module:
        if module.testzip() is not None:
            raise ValueError("Module archive failed ZIP verification")
    print(f"{path} ({path.stat().st_size} bytes, bundled_oem={len(bundled_oem)})")


if __name__ == "__main__":
    main()

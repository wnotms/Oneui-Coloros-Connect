"""Package the verified ColorOS 15 AccessoryFramework APK, P2P bridge, WebUI, bundled LSPosed compat APK, and optional OPPO OEM APKs into a unified KernelSU module for SM-X710."""
import argparse
import hashlib
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile

ROOT = Path(__file__).resolve().parent
APK_SHA256 = "9a8527949a5c4eda363390403954efd85aa4eb960b044b96a7be873ccec5503c"
DEFAULT_ACC_APK = ROOT / "oem_apks" / "AccessoryFramework_15.6.45.apk"
DEFAULT_COMPAT_APK = ROOT / "dist" / "TabS9-OplusCompat.apk"
DEFAULT_OEM_DIR = ROOT / "oem_apks"

# Verified OPD2404 C.23 user-space OEM APKs installed strictly into user 0.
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

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("apk", nargs="?", type=Path, default=DEFAULT_ACC_APK,
                    help="Verified OPD2404 C.23 AccessoryFramework 15.6.45 APK")
parser.add_argument("--compat-apk", type=Path, default=DEFAULT_COMPAT_APK,
                    help="Built TabS9-OplusCompat.apk to auto-install into user 0 during KSU flash")
parser.add_argument("--oem-dir", type=Path, default=DEFAULT_OEM_DIR,
                    help="Directory containing the 4 verified OPPO user-space APKs")
parser.add_argument("--no-oem-apks", action="store_true",
                    help="Build slim KSU ZIP without bundling the 4 user-space OPPO OEM APKs")
args = parser.parse_args()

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

CUSTOMIZE_SH = """#!/system/bin/sh
[ "$(getprop ro.product.model)" = SM-X710 ] || abort "Requires SM-X710"
[ "$(getprop ro.build.version.sdk)" = 35 ] || abort "Requires Android 15"
chmod 0755 "$MODPATH/service.sh"
chmod 0755 "$MODPATH/p2p_route.sh"
chmod 0755 "$MODPATH/bin/tabs9_p2p_bridge"

install_user0_apk() {
    apk_path=$1
    pkg=$2
    min_vc=$3
    force=$4
    [ -f "$apk_path" ] || return 0
    if [ "$force" != "1" ] && pm path --user 0 "$pkg" >/dev/null 2>&1; then
        cur_vc=$(dumpsys package "$pkg" 2>/dev/null | grep -m1 "versionCode=" | sed -E 's/.*versionCode=([0-9]+).*/\\1/')
        if [ -n "$cur_vc" ] && [ "$cur_vc" -ge "$min_vc" ] 2>/dev/null; then
            ui_print "- Skipping $pkg (already installed v$cur_vc in user 0)"
            return 0
        fi
    fi
    ui_print "- Installing $pkg to user 0..."
    apk_size=$(wc -c < "$apk_path" | tr -d '[:space:]')
    if pm install --user 0 -r -S "$apk_size" < "$apk_path" >/dev/null 2>&1; then
        ui_print "- Installed $pkg (user 0)"
    else
        ui_print "! Warning: pm install --user 0 failed for $pkg"
    fi
}

if [ -d "$MODPATH/apk" ]; then
    if [ "$(getprop sys.boot_completed)" = "1" ] && command -v pm >/dev/null 2>&1; then
        install_user0_apk "$MODPATH/apk/OplusAccount_CN_9.9.401.apk" com.oplus.account 909401 0
        install_user0_apk "$MODPATH/apk/NDSF_15.0.10.apk" com.oplus.ndsf 1500000010 0
        install_user0_apk "$MODPATH/apk/OPSynergy_15.15.11.apk" com.oplus.linker 150150011 0
        install_user0_apk "$MODPATH/apk/PadConnect_15.10.8.apk" com.oplus.padconnect 15010008 0
        install_user0_apk "$MODPATH/apk/TabS9-OplusCompat.apk" local.tabs9.opluscompat 0 1
    else
        ui_print "! Boot not completed; install APKs manually after reboot"
    fi
    rm -rf "$MODPATH/apk"
fi

if [ "$(getprop sys.boot_completed)" = "1" ] && command -v dumpsys >/dev/null 2>&1; then
    for pkg in local.tabs9.opluscompat com.heytap.accessory com.oplus.padconnect com.oplus.linker com.oplus.ndsf com.oplus.account; do
        dumpsys deviceidle whitelist "+$pkg" >/dev/null 2>&1 || true
    done
fi

ui_print "- Done. Enable 'Tab S9 OPPO Compat' in LSPosed Manager if first install, then reboot."
"""

with ZipFile(path, "w", compression=ZIP_DEFLATED) as module:
    module.writestr("module.prop", """id=tabs9_oplus_bluetooth
name=Tab S9 OPPO Bluetooth
version=1.1.0
versionCode=10100
author=Local Tab S9 Development
description=All-in-one Tab S9 OPPO interconnectivity KSU module: mounts AccessoryFramework with LOCAL_MAC_ADDRESS, installs OPPO OEM APKs + TabS9-OplusCompat strictly into user 0, exempts interconnectivity/account packages from Android 15 background blocking, runs the zero-polling vdata0 <-> Wi-Fi P2P L3 bridge, and provides a fast KernelSU WebUI dashboard on SM-X710.
""")
    module.writestr("customize.sh", CUSTOMIZE_SH)
    route_script = ROOT / "native" / "p2p_route.sh"
    module.writestr("p2p_route.sh", route_script.read_text(encoding="utf-8"))
    module.writestr("service.sh", """#!/system/bin/sh
# Event-driven startup: launch tabs9_p2p_bridge once and exit (zero background polling).
MODDIR="${0%/*}"
exec "$MODDIR/p2p_route.sh" restart_bridge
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
    bridge_bin = ROOT / "native" / "tabs9_p2p_bridge"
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

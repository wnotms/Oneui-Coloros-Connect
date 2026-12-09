#!/system/bin/sh
SDK=$(getprop ro.build.version.sdk)
MODEL=$(getprop ro.product.model)
MFR=$(getprop ro.product.manufacturer)
case "$SDK" in
    ''|*[!0-9]*) abort "Unable to determine Android SDK version ($SDK)" ;;
esac
[ "$SDK" -ge 35 ] || abort "Requires Android 15+ (SDK >= 35, got $SDK)"
if [ -n "$MFR" ]; then
    case "$MFR" in
        [Ss][Aa][Mm][Ss][Uu][Nn][Gg]) ;;
        *) abort "Requires a Samsung One UI device (got $MFR $MODEL)" ;;
    esac
fi
if [ "$MODEL" != SM-X710 ] || [ "$SDK" != 35 ]; then
    ui_print "! Warning: untested device/SDK ($MODEL / SDK $SDK); validated on SM-X710 / Android 15 (SDK 35)"
fi
chmod 0755 "$MODPATH/service.sh"
chmod 0755 "$MODPATH/p2p_route.sh"
chmod 0755 "$MODPATH/bin/tabs9_p2p_bridge"

[ "$(getprop sys.boot_completed)" = 1 ] && command -v pm >/dev/null 2>&1 ||
    abort "Android package manager unavailable. Install this module after Android finishes booting."

install_user0_apk() {
    file="$MODPATH/apk/$1"
    pkg=$2 version=$3 digest=$4
    path=$(pm path --user 0 "$pkg" 2>/dev/null | sed -n '1s/^package://p')
    if [ -n "$path" ]; then
        actual=$(sha256sum "$path") || return 1
        if [ "${actual%% *}" = "$digest" ]; then
            ui_print "- Verified $pkg (user 0)"
            return 0
        fi
    fi
    if [ ! -f "$file" ]; then
        ui_print "! $pkg requires the verified v$version APK; it is missing or differs from the installed copy"
        return 1
    fi
    actual=$(sha256sum "$file") || return 1
    if [ "${actual%% *}" != "$digest" ]; then
        ui_print "! $pkg v$version payload checksum mismatch"
        return 1
    fi
    # PackageManager enforces signer continuity and rejects unsupported downgrades.
    size=$(stat -c %s "$file") || return 1
    if ! result=$(pm install --user 0 -r -S "$size" < "$file" 2>&1); then
        ui_print "! $pkg v$version installation failed: $result"
        return 1
    fi
    path=$(pm path --user 0 "$pkg" 2>/dev/null | sed -n '1s/^package://p')
    actual=$(sha256sum "$path" 2>/dev/null) || return 1
    if [ "${actual%% *}" != "$digest" ]; then
        ui_print "! $pkg v$version post-install APK verification failed: $result"
        return 1
    fi
    ui_print "- Verified $pkg (user 0)"
}

# Account login is optional only when no account component is present.
optional_account_failure() {
    if pm path --user 0 com.oplus.account 2>/dev/null | grep -q '^package:'; then
        abort "Installed OPPO account component does not match the supported APK"
    fi
    ui_print "! Optional OPPO account login unavailable"
}

# Cross-device file service is optional when not bundled or not installed.
optional_dfs_failure() {
    if pm path --user 0 com.oplus.dfs 2>/dev/null | grep -q '^package:'; then
        abort "Installed OPPO cross-device file service does not match the supported APK"
    fi
    ui_print "! Optional OPPO cross-device file service (com.oplus.dfs) unavailable"
}

@INSTALL_PACKAGES@
rm -rf "$MODPATH/apk"

if [ "$(getprop sys.boot_completed)" = "1" ] && command -v dumpsys >/dev/null 2>&1; then
    for pkg in local.tabs9.opluscompat com.heytap.accessory com.oplus.padconnect com.oplus.linker com.oplus.ndsf com.oplus.account com.oplus.dfs; do
        dumpsys deviceidle whitelist "+$pkg" >/dev/null 2>&1 || true
    done
fi

if [ "$(getprop sys.boot_completed)" = "1" ] && command -v appops >/dev/null 2>&1 \
        && pm path --user 0 com.oplus.dfs 2>/dev/null | grep -q '^package:'; then
    appops set --user 0 com.oplus.dfs MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 || true
fi

ui_print "- Done. Enable 'Tab S9 OPPO Compat' in LSPosed Manager if first install, then reboot."

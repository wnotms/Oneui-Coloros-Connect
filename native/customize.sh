#!/system/bin/sh
[ "$(getprop ro.product.model)" = SM-X710 ] || abort "Requires SM-X710"
[ "$(getprop ro.build.version.sdk)" = 35 ] || abort "Requires Android 15"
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

@INSTALL_PACKAGES@
rm -rf "$MODPATH/apk"

if [ "$(getprop sys.boot_completed)" = "1" ] && command -v dumpsys >/dev/null 2>&1; then
    for pkg in local.tabs9.opluscompat com.heytap.accessory com.oplus.padconnect com.oplus.linker com.oplus.ndsf com.oplus.account; do
        dumpsys deviceidle whitelist "+$pkg" >/dev/null 2>&1 || true
    done
fi

ui_print "- Done. Enable 'Tab S9 OPPO Compat' in LSPosed Manager if first install, then reboot."

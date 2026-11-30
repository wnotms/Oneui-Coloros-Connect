#!/system/bin/sh
# Invoked serially by the bridge while it owns its process lock.
set -eu
umask 077
MODDIR=${0%/*}
STATE=/dev/.tabs9_vdata_route
VDEV=vdata0
VNET=10.250.0.0/30
VPEER=10.250.0.2
TABLE=250
PREF_IN=12505
PREF_OUT=12510

route_entry() {
    action=$1
    case "$2" in
        local) ip -4 route "$action" "$VNET" dev "$VDEV" scope link proto 99 table "$TABLE" ;;
        subnet) ip -4 route "$action" "${GW%.*}.0/24" dev "$IFACE" scope link proto 99 table "$TABLE" ;;
        default) ip -4 route "$action" default via "$GW" dev "$IFACE" proto 99 table "$TABLE" ;;
        incoming) ip -4 rule "$action" pref "$PREF_IN" iif "$IFACE" to "$VPEER/32" lookup "$TABLE" ;;
        outgoing) ip -4 rule "$action" pref "$PREF_OUT" iif "$VDEV" lookup "$TABLE" ;;
    esac
}

firewall() {
    case "$1" in
        forward_out) shift; iptables -w "$@" FORWARD -i "$VDEV" -o "$IFACE" -j ACCEPT ;;
        forward_in) shift; iptables -w "$@" FORWARD -i "$IFACE" -o "$VDEV" -j ACCEPT ;;
        nat) shift; iptables -w -t nat "$@" POSTROUTING -s "$VNET" -o "$IFACE" -j MASQUERADE ;;
    esac
}

remove_entry() {
    # A vanished interface or interrupted install can already have removed the entry.
    route_entry del "$1" 2>/dev/null && return 0
    case "$1" in
        incoming|outgoing)
            pref=$PREF_IN
            [ "$1" != outgoing ] || pref=$PREF_OUT
            rules=$(ip -4 rule show) || return 1
            ! printf '%s\n' "$rules" | grep -Eq "^[[:space:]]*$pref:.*lookup $TABLE([[:space:]]|$)" ;;
        *)
            case "$1" in
                local) prefix=$VNET ;;
                subnet) prefix="${GW%.*}.0/24" ;;
                default) prefix=0.0.0.0/0 ;;
            esac
            entries=$(ip -4 route show table "$TABLE" proto 99 exact "$prefix" 2>/dev/null) || entries=""
            [ -z "$entries" ] ;;
    esac
}

set_iface_value() {
    nic=$1 key=$2 value=$3 mark=$4
    path=/proc/sys/net/ipv4/conf/$nic/$key
    old=$(cat "$path")
    [ "$old" != "$value" ] || return 0
    idx=$(cat "/sys/class/net/$nic/ifindex")
    printf '%s %s %s %s %s\n' "$nic" "$idx" "$key" "$old" "$value" > "$STATE/$mark"
    echo "$value" > "$path"
}

restore_iface_value() {
    read -r nic idx key old installed < "$STATE/$1" || return 1
    path=/proc/sys/net/ipv4/conf/$nic/$key
    [ -e "$path" ] || return 0
    [ "$(cat "/sys/class/net/$nic/ifindex")" = "$idx" ] || return 0
    [ "$(cat "$path")" = "$installed" ] || return 0
    echo "$old" > "$path"
}

clear_route() {
    [ -d "$STATE" ] || return 0
    if [ -s "$STATE/peer" ]; then
        read -r GW IFACE < "$STATE/peer"
        for k in nat forward_in forward_out outgoing incoming default subnet local rp_out rp_in fwd_out fwd_in; do
            [ -f "$STATE/$k" ] || continue
            case "$k" in
                nat|forward_in|forward_out)
                    if firewall "$k" -C; then firewall "$k" -D || return 1; fi ;;
                outgoing|incoming|default|subnet|local) remove_entry "$k" || return 1 ;;
                *) restore_iface_value "$k" || return 1 ;;
            esac
            rm -f "$STATE/$k"
        done
    fi
    rm -f "$STATE/peer" "$STATE/active"
    rmdir "$STATE"
}

apply_route() {
    clear_route
    GW=$1 IFACE=$2
    ip -4 addr show dev "$IFACE" | grep -q 'inet '
    # Refuse occupied policy space. Never overwrite a route or remove a foreign rule.
    rules=$(ip -4 rule show)
    if printf '%s\n' "$rules" | grep -Eq "^[[:space:]]*($PREF_IN|$PREF_OUT):|lookup $TABLE([[:space:]]|$)"; then return 1; fi
    routes=$(ip -4 route show table "$TABLE" 2>/dev/null) || routes=""
    [ -z "$routes" ]
    mkdir -m 700 "$STATE"
    trap 'rc=$?; trap - EXIT; if [ "$rc" != 0 ]; then clear_route; fi; exit "$rc"' EXIT
    printf '%s %s\n' "$GW" "$IFACE" > "$STATE/peer"

    # Per-interface forwarding avoids changing system-wide forwarding defaults.
    set_iface_value "$VDEV" forwarding 1 fwd_in
    set_iface_value "$IFACE" forwarding 1 fwd_out
    rp=0
    [ "$(cat /proc/sys/net/ipv4/conf/all/rp_filter)" = 0 ] || rp=2
    set_iface_value "$VDEV" rp_filter "$rp" rp_in
    set_iface_value "$IFACE" rp_filter "$rp" rp_out
    for k in local subnet default incoming outgoing; do
        : > "$STATE/$k"
        if ! route_entry add "$k"; then rm -f "$STATE/$k"; return 1; fi
    done
    for k in forward_out forward_in nat; do
        if ! firewall "$k" -C 2>/dev/null; then
            : > "$STATE/$k"
            if ! firewall "$k" -I; then rm -f "$STATE/$k"; return 1; fi
        fi
    done
    cp "$STATE/peer" "$STATE/active"
}

case "$1" in
    init)
        clear_route
        ip addr replace 10.250.0.1/30 dev "$VDEV"
        ip link set dev "$VDEV" mtu 1400 up
        for pkg in local.tabs9.opluscompat com.heytap.accessory com.oplus.padconnect com.oplus.linker com.oplus.ndsf com.oplus.account; do
            dumpsys deviceidle whitelist "+$pkg" >/dev/null 2>&1 || true
        done ;;
    apply) apply_route "$2" "$3" ;;
    clear) clear_route ;;
    supervise)
        delay=1
        while [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]; do
            started=$(date +%s)
            "$MODDIR/bin/tabs9_p2p_bridge" "$MODDIR/p2p_route.sh" || :
            if [ "$(($(date +%s) - started))" -ge 60 ]; then delay=1; fi
            sleep "$delay"
            if [ "$delay" -lt 32 ]; then delay=$((delay * 2)); fi
        done ;;
    restart_bridge)
        # The boot supervisor is the sole launcher, including during retry backoff.
        killall tabs9_p2p_bridge ;;
    *) exit 1 ;;
esac

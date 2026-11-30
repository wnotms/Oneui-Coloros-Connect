#!/system/bin/sh
# Invoked serially by the bridge while it owns its process lock.
set -eu
umask 077
MODDIR=${0%/*}
STATE=/dev/.tabs9_vdata_route
VDEV=vdata0
VNET=10.250.0.0/30
VPEER=10.250.0.2
VNET6=fd59:7ab9::/64
VLOCAL6=fd59:7ab9::1/64
VPEER6=fd59:7ab9::2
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

route_entry6() {
    action=$1
    case "$2" in
        v6_local) ip -6 route "$action" "$VNET6" dev "$VDEV" scope link proto 99 table "$TABLE" ;;
        v6_default) ip -6 route "$action" default via "$GW6" dev "$IFACE" proto 99 table "$TABLE" ;;
        v6_incoming) ip -6 rule "$action" pref "$PREF_IN" iif "$IFACE" to "$VPEER6/128" lookup "$TABLE" ;;
        v6_outgoing) ip -6 rule "$action" pref "$PREF_OUT" iif "$VDEV" lookup "$TABLE" ;;
    esac
}

firewall() {
    case "$1" in
        forward_out) shift; iptables -w "$@" FORWARD -i "$VDEV" -o "$IFACE" -j ACCEPT ;;
        forward_in) shift; iptables -w "$@" FORWARD -i "$IFACE" -o "$VDEV" -j ACCEPT ;;
        nat) shift; iptables -w -t nat "$@" POSTROUTING -s "$VNET" -o "$IFACE" -j MASQUERADE ;;
    esac
}

firewall6() {
    case "$1" in
        v6_forward_out) shift; ip6tables -w "$@" FORWARD -i "$VDEV" -o "$IFACE" -j ACCEPT ;;
        v6_forward_in) shift; ip6tables -w "$@" FORWARD -i "$IFACE" -o "$VDEV" -j ACCEPT ;;
        v6_nat) shift; ip6tables -w -t nat "$@" POSTROUTING -s "$VNET6" -o "$IFACE" -j SNAT --to-source "$SRC6" ;;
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

set_iface_value6() {
    nic=$1 key=$2 value=$3 mark=$4
    path=/proc/sys/net/ipv6/conf/$nic/$key
    [ -e "$path" ] || return 1
    old=$(cat "$path")
    [ "$old" != "$value" ] || return 0
    idx=$(cat "/sys/class/net/$nic/ifindex")
    printf '%s %s %s %s %s\n' "$nic" "$idx" "$key" "$old" "$value" > "$STATE/$mark"
    echo "$value" > "$path"
}

restore_iface_value6() {
    read -r nic idx key old installed < "$STATE/$1" || return 0
    path=/proc/sys/net/ipv6/conf/$nic/$key
    [ -e "$path" ] || return 0
    [ "$(cat "/sys/class/net/$nic/ifindex")" = "$idx" ] || return 0
    [ "$(cat "$path")" = "$installed" ] || return 0
    echo "$old" > "$path" 2>/dev/null || true
}

clear_v6() {
    if [ -s "$STATE/peer6" ]; then
        read -r GW6 IFACE SRC6 < "$STATE/peer6"
        for k in v6_nat v6_forward_in v6_forward_out v6_outgoing v6_incoming v6_default v6_local v6_fwd_out v6_fwd_in; do
            [ -f "$STATE/$k" ] || continue
            case "$k" in
                v6_nat|v6_forward_in|v6_forward_out)
                    if firewall6 "$k" -C 2>/dev/null; then firewall6 "$k" -D 2>/dev/null || true; fi ;;
                v6_outgoing|v6_incoming|v6_default|v6_local)
                    route_entry6 del "$k" 2>/dev/null || true ;;
                *) restore_iface_value6 "$k" ;;
            esac
            rm -f "$STATE/$k"
        done
    fi
    rm -f "$STATE/peer6" "$STATE/v6_active"
}

apply_v6() {
    GW6=$1 IFACE=$2
    [ -n "$GW6" ] || return 0
    command -v ip6tables >/dev/null 2>&1 || return 0
    # Require a globally routable IPv6 unicast address (2000::/3), ignoring P2P-local ULA (fc00::/7).
    SRC6=$(ip -6 addr show dev "$IFACE" scope global 2>/dev/null \
        | sed -n 's/.*inet6 \([23][0-9a-fA-F:]*\)\/.*/\1/p' | head -n 1)
    [ -n "$SRC6" ] || return 0
    rules6=$(ip -6 rule show 2>/dev/null) || return 0
    if printf '%s\n' "$rules6" | grep -Eq "^[[:space:]]*($PREF_IN|$PREF_OUT):|lookup $TABLE([[:space:]]|$)"; then
        return 0
    fi
    routes6=$(ip -6 route show table "$TABLE" 2>/dev/null) || routes6=""
    [ -z "$routes6" ] || return 0

    printf '%s %s %s\n' "$GW6" "$IFACE" "$SRC6" > "$STATE/peer6"
    if ! set_iface_value6 "$VDEV" forwarding 1 v6_fwd_in \
        || ! set_iface_value6 "$IFACE" forwarding 1 v6_fwd_out; then
        clear_v6
        return 0
    fi
    for k in v6_local v6_default v6_incoming v6_outgoing; do
        : > "$STATE/$k"
        if ! route_entry6 add "$k" 2>/dev/null; then
            rm -f "$STATE/$k"
            clear_v6
            return 0
        fi
    done
    for k in v6_forward_out v6_forward_in v6_nat; do
        if ! firewall6 "$k" -C 2>/dev/null; then
            : > "$STATE/$k"
            if ! firewall6 "$k" -I 2>/dev/null; then
                rm -f "$STATE/$k"
                clear_v6
                return 0
            fi
        fi
    done
    cp "$STATE/peer6" "$STATE/v6_active"
}

clear_route() {
    [ -d "$STATE" ] || return 0
    clear_v6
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
    GW=$1 IFACE=$2 GW6=${3:-}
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
    apply_v6 "$GW6" "$IFACE"
}

case "$1" in
    init)
        clear_route
        ip addr replace 10.250.0.1/30 dev "$VDEV"
        ip -6 addr replace "$VLOCAL6" dev "$VDEV" nodad 2>/dev/null || true
        ip link set dev "$VDEV" mtu 1400 up
        for pkg in local.tabs9.opluscompat com.heytap.accessory com.oplus.padconnect com.oplus.linker com.oplus.ndsf com.oplus.account; do
            dumpsys deviceidle whitelist "+$pkg" >/dev/null 2>&1 || true
        done ;;
    apply) apply_route "$2" "$3" "${4:-}" ;;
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

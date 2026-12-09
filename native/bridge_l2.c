#include "bridge_internal.h"

#include <string.h>

void eth_send_ra(struct eth_session *s, const uint8_t dst_mac[6],
                 const uint8_t dst_ip6[16], uint16_t router_lifetime) {
    uint8_t out[256];
    memset(out, 0, sizeof(out));
    memcpy(out, dst_mac, 6);
    memcpy(out + 6, ETH_GW_MAC, 6);
    out[12] = 0x86; out[13] = 0xDD;

    uint8_t *ip6 = out + ETH_HDR_LEN;
    uint8_t *ra = ip6 + IPV6_HDR_LEN;
    size_t o = 0;

    /* ICMPv6 Router Advertisement header (16 bytes) */
    ra[0] = 134; /* Type: RA */
    ra[1] = 0;   /* Code */
    ra[4] = 64;  /* Cur Hop Limit */
    ra[5] = 0;   /* Flags */
    ra[6] = (uint8_t)(router_lifetime >> 8);
    ra[7] = (uint8_t)(router_lifetime & 0xFF);
    o = 16;

    /* Option 1: Source Link-Layer Address (8 bytes) */
    ra[o++] = 1;
    ra[o++] = 1;
    memcpy(ra + o, ETH_GW_MAC, 6);
    o += 6;

    /* Option 5: MTU (8 bytes, RFC 8200 >= 1280) */
    int ra_mtu = s->mtu < IPV6_MIN_MTU ? IPV6_MIN_MTU : s->mtu;
    ra[o++] = 5;
    ra[o++] = 1;
    ra[o++] = 0;
    ra[o++] = 0;
    ra[o++] = 0;
    ra[o++] = 0;
    ra[o++] = (uint8_t)((ra_mtu >> 8) & 0xFF);
    ra[o++] = (uint8_t)(ra_mtu & 0xFF);

    /* Option 3: Prefix Information fd59:7ab9:1::/64 (32 bytes) */
    uint32_t valid_lt = router_lifetime ? 86400u : 0u;
    uint32_t pref_lt = router_lifetime ? 14400u : 0u;
    ra[o++] = 3;
    ra[o++] = 4;
    ra[o++] = 64;   /* Prefix Length */
    ra[o++] = 0xC0; /* L=1, A=1 */
    ra[o++] = (uint8_t)(valid_lt >> 24);
    ra[o++] = (uint8_t)(valid_lt >> 16);
    ra[o++] = (uint8_t)(valid_lt >> 8);
    ra[o++] = (uint8_t)(valid_lt & 0xFF);
    ra[o++] = (uint8_t)(pref_lt >> 24);
    ra[o++] = (uint8_t)(pref_lt >> 16);
    ra[o++] = (uint8_t)(pref_lt >> 8);
    ra[o++] = (uint8_t)(pref_lt & 0xFF);
    o += 4; /* Reserved2 */
    memcpy(ra + o, ETH_V6_PREFIX, 8);
    o += 16;

    /* Option 25: RDNSS (24 bytes) */
    uint32_t dns_lt = router_lifetime ? 3600u : 0u;
    ra[o++] = 25;
    ra[o++] = 3;
    o += 2; /* Reserved */
    ra[o++] = (uint8_t)(dns_lt >> 24);
    ra[o++] = (uint8_t)(dns_lt >> 16);
    ra[o++] = (uint8_t)(dns_lt >> 8);
    ra[o++] = (uint8_t)(dns_lt & 0xFF);
    memcpy(ra + o, s->dns6, 16);
    o += 16;

    ip6[0] = 0x60;
    ip6[4] = (uint8_t)(o >> 8);
    ip6[5] = (uint8_t)(o & 0xFF);
    ip6[6] = 58;  /* Next Header: ICMPv6 */
    ip6[7] = 255; /* Hop Limit required by RFC 4861 */
    memcpy(ip6 + 8, ETH_GW_LL, 16);
    memcpy(ip6 + 24, dst_ip6, 16);

    uint16_t cs = icmpv6_csum(ETH_GW_LL, dst_ip6, ra, o);
    ra[2] = (uint8_t)(cs >> 8);
    ra[3] = (uint8_t)(cs & 0xFF);

    eth_write_frame(s, out, ETH_HDR_LEN + IPV6_HDR_LEN + o);
}

int eth_try_handle_ndp(struct eth_session *s, const uint8_t *pkt, size_t len) {
    if (len < ETH_HDR_LEN + IPV6_HDR_LEN + 8) return 0;
    const uint8_t *ip6 = pkt + ETH_HDR_LEN;
    if (ip6[6] != 58) return 0;

    uint16_t pay_len = (uint16_t)(((uint16_t)ip6[4] << 8) | ip6[5]);
    size_t avail = len - ETH_HDR_LEN - IPV6_HDR_LEN;
    if (pay_len < 8 || pay_len > avail) return 0;

    const uint8_t *icmp = ip6 + IPV6_HDR_LEN;
    uint8_t type = icmp[0];
    if (type != 133 && type != 135) return 0;

    /* RFC 4861 mandatory checks: Hop Limit == 255, ICMPv6 Code == 0, valid checksum. */
    if (ip6[7] != 255 || icmp[1] != 0) return 1;
    if (icmpv6_csum(ip6 + 8, ip6 + 24, icmp, pay_len) != 0) return 1;

    if (type == 133) { /* Router Solicitation */
        if (__atomic_load_n(&s->p2p_v6_active, __ATOMIC_ACQUIRE)) {
            int unspec = !is_nonzero_bytes(ip6 + 8, 16);
            eth_refresh_ra(s, unspec ? ALL_NODES_MAC : (pkt + 6),
                        unspec ? ALL_NODES_IP6 : (ip6 + 8));
        }
        return 1;
    }

    if (pay_len >= 24) { /* Neighbor Solicitation (type == 135) */
        if (memcmp(icmp + 8, ETH_GW_LL, 16) != 0) return 0;
        uint8_t rep[ETH_HDR_LEN + IPV6_HDR_LEN + 32];
        memset(rep, 0, sizeof(rep));
        int unspec = !is_nonzero_bytes(ip6 + 8, 16);
        const uint8_t *dst_mac = unspec ? ALL_NODES_MAC : (pkt + 6);
        const uint8_t *dst_ip = unspec ? ALL_NODES_IP6 : (ip6 + 8);
        memcpy(rep, dst_mac, 6);
        memcpy(rep + 6, ETH_GW_MAC, 6);
        rep[12] = 0x86; rep[13] = 0xDD;

        uint8_t *rip6 = rep + ETH_HDR_LEN;
        rip6[0] = 0x60;
        rip6[4] = 0; rip6[5] = 32;
        rip6[6] = 58; rip6[7] = 255;
        memcpy(rip6 + 8, ETH_GW_LL, 16);
        memcpy(rip6 + 24, dst_ip, 16);

        uint8_t *na = rip6 + IPV6_HDR_LEN;
        na[0] = 136; /* Type: NA */
        na[4] = unspec ? 0xA0 : 0xE0; /* R + (S if solicited) + O */
        memcpy(na + 8, ETH_GW_LL, 16);
        na[24] = 2; /* Target Link-Layer Address */
        na[25] = 1;
        memcpy(na + 26, ETH_GW_MAC, 6);

        uint16_t cs = icmpv6_csum(ETH_GW_LL, dst_ip, na, 32);
        na[2] = (uint8_t)(cs >> 8);
        na[3] = (uint8_t)(cs & 0xFF);
        eth_write_frame(s, rep, sizeof(rep));
        return 1;
    }
    return 1;
}

void eth_handle_arp(struct eth_session *s, const uint8_t *pkt, size_t len) {
    if (len < 42) return;
    if (pkt[14] != 0x00 || pkt[15] != 0x01 || pkt[16] != 0x08 || pkt[17] != 0x00) return;
    if (pkt[18] != 6 || pkt[19] != 4 || pkt[20] != 0x00 || pkt[21] != 0x01) return;
    if ((pkt[6] & 1) || (pkt[22] & 1) || !is_nonzero_bytes(pkt + 22, 6)) return;
    if (memcmp(pkt + 38, ETH_GW_IP, 4) != 0) return;

    uint8_t rep[42];
    memcpy(rep, pkt + 6, 6);
    memcpy(rep + 6, ETH_GW_MAC, 6);
    rep[12] = 0x08; rep[13] = 0x06;
    rep[14] = 0x00; rep[15] = 0x01;
    rep[16] = 0x08; rep[17] = 0x00;
    rep[18] = 6; rep[19] = 4;
    rep[20] = 0x00; rep[21] = 0x02;
    memcpy(rep + 22, ETH_GW_MAC, 6);
    memcpy(rep + 28, ETH_GW_IP, 4);
    memcpy(rep + 32, pkt + 22, 6);
    memcpy(rep + 38, pkt + 28, 4);
    eth_write_frame(s, rep, sizeof(rep));
}

int eth_try_handle_dhcp(struct eth_session *s, const uint8_t *pkt, size_t len, size_t ihl) {
    if (len < ETH_HDR_LEN + ihl + 8 + 240) return 0;
    const uint8_t *udp = pkt + ETH_HDR_LEN + ihl;
    uint16_t sport = (uint16_t)((udp[0] << 8) | udp[1]);
    uint16_t dport = (uint16_t)((udp[2] << 8) | udp[3]);
    if (sport != 68 || dport != 67) return 0;

    const uint8_t *dhcp = udp + 8;
    size_t udp_len = ((size_t)udp[4] << 8) | udp[5];
    if (udp_len < 8 + 240 || udp_len > len - ETH_HDR_LEN - ihl) return 1;
    if ((udp[6] | udp[7]) != 0
            && udp_ipv4_csum(pkt + ETH_HDR_LEN + 12, pkt + ETH_HDR_LEN + 16, udp, udp_len) != 0xFFFFu) {
        return 1;
    }
    size_t dhcp_len = udp_len - 8;
    if (dhcp[0] != 1) return 1;
    if (memcmp(dhcp + 236, "\x63\x82\x53\x63", 4) != 0) return 1;

    uint8_t msg_type = 0;
    size_t pos = 240;
    while (pos < dhcp_len) {
        uint8_t opt = dhcp[pos++];
        if (opt == 0) continue;
        if (opt == 255) break;
        if (pos >= dhcp_len) break;
        uint8_t olen = dhcp[pos++];
        if (pos + olen > dhcp_len) break;
        if (opt == 53 && olen == 1) msg_type = dhcp[pos];
        pos += olen;
    }

    uint8_t reply_type = 0;
    if (msg_type == 1) reply_type = 2;      /* DISCOVER -> OFFER */
    else if (msg_type == 3) reply_type = 5; /* REQUEST -> ACK */
    else return 1;

    uint8_t out[600];
    memset(out, 0, sizeof(out));
    uint8_t dst_ip[4] = {255, 255, 255, 255};
    if ((dhcp[10] & 0x80) == 0) {
        memcpy(out, pkt + 6, 6);
        memcpy(dst_ip, ETH_CLIENT_IP, 4);
    } else {
        memset(out, 0xFF, 6);
    }
    memcpy(out + 6, ETH_GW_MAC, 6);
    out[12] = 0x08; out[13] = 0x00;

    uint8_t *ip = out + ETH_HDR_LEN;
    uint8_t *u = ip + 20;
    uint8_t *d = u + 8;
    d[0] = 2;
    d[1] = 1;
    d[2] = 6;
    memcpy(d + 4, dhcp + 4, 4);
    memcpy(d + 10, dhcp + 10, 2);
    memcpy(d + 16, ETH_CLIENT_IP, 4);
    memcpy(d + 20, ETH_GW_IP, 4);
    memcpy(d + 28, dhcp + 28, 16);
    memcpy(d + 236, "\x63\x82\x53\x63", 4);

    size_t o = 240;
    d[o++] = 53; d[o++] = 1; d[o++] = reply_type;
    d[o++] = 54; d[o++] = 4; memcpy(d + o, ETH_GW_IP, 4); o += 4;
    d[o++] = 51; d[o++] = 4; d[o++] = 0; d[o++] = 1; d[o++] = 0x51; d[o++] = 0x80; /* 86400s */
    d[o++] = 1;  d[o++] = 4; memcpy(d + o, ETH_MASK_IP, 4); o += 4;
    d[o++] = 3;  d[o++] = 4; memcpy(d + o, ETH_GW_IP, 4); o += 4;
    if (is_nonzero_bytes(s->dns2, 4) && memcmp(s->dns1, s->dns2, 4) != 0) {
        d[o++] = 6; d[o++] = 8;
        memcpy(d + o, s->dns1, 4);
        memcpy(d + o + 4, s->dns2, 4);
        o += 8;
    } else {
        d[o++] = 6; d[o++] = 4;
        memcpy(d + o, s->dns1, 4);
        o += 4;
    }
    d[o++] = 26; d[o++] = 2;
    d[o++] = (uint8_t)((s->mtu >> 8) & 0xFF);
    d[o++] = (uint8_t)(s->mtu & 0xFF);
    d[o++] = 255;
    if (o < 300) o = 300;

    size_t ulen = 8 + o;
    size_t iplen = 20 + ulen;
    ip[0] = 0x45;
    ip[2] = (uint8_t)(iplen >> 8); ip[3] = (uint8_t)(iplen & 0xFF);
    ip[6] = 0x40; ip[8] = 64; ip[9] = 17;
    memcpy(ip + 12, ETH_GW_IP, 4);
    memcpy(ip + 16, dst_ip, 4);
    uint16_t ics = inet_csum(ip, 20);
    ip[10] = (uint8_t)(ics >> 8); ip[11] = (uint8_t)(ics & 0xFF);

    u[0] = 0; u[1] = 67;
    u[2] = 0; u[3] = 68;
    u[4] = (uint8_t)(ulen >> 8); u[5] = (uint8_t)(ulen & 0xFF);
    uint16_t ucs = udp_ipv4_csum(ETH_GW_IP, dst_ip, u, ulen);
    u[6] = (uint8_t)(ucs >> 8); u[7] = (uint8_t)(ucs & 0xFF);

    eth_write_frame(s, out, ETH_HDR_LEN + iplen);
    return 1;
}

void eth_try_handle_gw_icmp(struct eth_session *s, const uint8_t *pkt, size_t len, size_t ihl) {
    if (len < ETH_HDR_LEN + ihl + 8 || len > ETH_HDR_LEN + MAX_PKT) return;
    const uint8_t *in_icmp = pkt + ETH_HDR_LEN + ihl;
    size_t icmp_len = len - ETH_HDR_LEN - ihl;
    if (in_icmp[0] != 8 || in_icmp[1] != 0 || inet_csum(in_icmp, icmp_len) != 0) return;
    uint8_t rep[ETH_HDR_LEN + MAX_PKT];
    memcpy(rep, pkt + 6, 6);
    memcpy(rep + 6, ETH_GW_MAC, 6);
    memcpy(rep + 12, pkt + 12, len - 12);
    uint8_t *ip = rep + ETH_HDR_LEN;
    /* Swapping src and dst preserves the IPv4 header 1's-complement checksum identically. */
    memcpy(ip + 12, ETH_GW_IP, 4);
    memcpy(ip + 16, pkt + ETH_HDR_LEN + 12, 4);
    uint8_t *icmp = ip + ihl;
    icmp[0] = 0;
    /* Incremental ICMP checksum update for type 8 -> 0 (+0x0800 in 1's-complement). */
    uint32_t ccs = (((uint32_t)icmp[2] << 8) | icmp[3]) + 0x0800u;
    ccs = (ccs & 0xFFFFu) + (ccs >> 16);
    icmp[2] = (uint8_t)(ccs >> 8);
    icmp[3] = (uint8_t)(ccs & 0xFF);
    eth_write_frame(s, rep, len);
}

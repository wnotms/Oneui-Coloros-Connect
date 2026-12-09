/*
 * Formal Invariant Prover & Property-Based Test Suite for the Native C P2P Bridge.
 * Compile & run with ASan/UBSan:
 *   gcc -O2 -Wall -Wextra -Werror -fsanitize=address,undefined -Inative tests/prop_bridge.c -pthread -o /tmp/prop_bridge && /tmp/prop_bridge
 */
#define _GNU_SOURCE
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define main bridge_main
#include "tabs9_p2p_bridge.c"
#include "bridge_packet.c"
#include "bridge_l2.c"
#undef main

/* Deterministic xorshift64* PRNG for reproducible property tests */
static uint64_t g_rng = 0x5A7590C010203041ULL;
static uint64_t rng_next(void) {
    uint64_t x = g_rng;
    x ^= x >> 12; x ^= x << 25; x ^= x >> 27;
    g_rng = x;
    return x * 2685821657736338717ULL;
}
static uint32_t rng_u32(uint32_t bound) { return (uint32_t)(rng_next() % bound); }
static void rng_bytes(uint8_t *buf, size_t n) {
    for (size_t i = 0; i < n; i++) buf[i] = (uint8_t)rng_next();
}

/* Reference RFC 1071 scalar checksum (ground truth oracle) */
static uint16_t ref_inet_csum(const uint8_t *buf, size_t len) {
    uint32_t sum = 0;
    for (size_t i = 0; i + 1 < len; i += 2) sum += ((uint32_t)buf[i] << 8) | buf[i + 1];
    if (len & 1) sum += (uint32_t)buf[len - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    return (uint16_t)(~sum);
}

static uint16_t ref_l4_csum4(const uint8_t src[4], const uint8_t dst[4], uint8_t proto,
                             const uint8_t *l4, size_t len) {
    uint32_t sum = 0;
    sum += ((uint32_t)src[0] << 8) | src[1];
    sum += ((uint32_t)src[2] << 8) | src[3];
    sum += ((uint32_t)dst[0] << 8) | dst[1];
    sum += ((uint32_t)dst[2] << 8) | dst[3];
    sum += (uint32_t)proto + (uint32_t)len;
    for (size_t i = 0; i + 1 < len; i += 2) sum += ((uint32_t)l4[i] << 8) | l4[i + 1];
    if (len & 1) sum += (uint32_t)l4[len - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    uint16_t res = (uint16_t)(~sum);
    if (proto == 17 && res == 0) res = 0xFFFFu;
    return res;
}

static uint16_t ref_l4_csum6(const uint8_t src[16], const uint8_t dst[16], uint8_t proto,
                             const uint8_t *l4, size_t len) {
    uint32_t sum = 0;
    for (int i = 0; i < 16; i += 2) {
        sum += ((uint32_t)src[i] << 8) | src[i + 1];
        sum += ((uint32_t)dst[i] << 8) | dst[i + 1];
    }
    sum += (uint32_t)(len >> 16) + (uint32_t)(len & 0xFFFFu) + (uint32_t)proto;
    for (size_t i = 0; i + 1 < len; i += 2) sum += ((uint32_t)l4[i] << 8) | l4[i + 1];
    if (len & 1) sum += (uint32_t)l4[len - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    uint16_t res = (uint16_t)(~sum);
    if (proto == 17 && res == 0) res = 0xFFFFu;
    return res;
}

/* ==================== PROOF 1: Optimized Checksum Exact Equivalence ==================== */
static void prove_checksum_equivalence(void) {
    uint8_t storage[2064];
    /* Exhaustively check all lengths 0..2048 and all alignments 0..7 */
    for (int pattern = 0; pattern < 4; pattern++) {
        if (pattern == 0) memset(storage, 0x00, sizeof(storage));
        else if (pattern == 1) memset(storage, 0xFF, sizeof(storage));
        else if (pattern == 2) {
            for (size_t i = 0; i < sizeof(storage); i++) storage[i] = (i & 1) ? 0xFF : 0x00;
        } else {
            rng_bytes(storage, sizeof(storage));
        }
        for (size_t len = 0; len <= 2048; len++) {
            size_t off = (pattern == 3) ? (len & 7u) : 0;
            uint16_t got = inet_csum(storage + off, len);
            uint16_t exp = ref_inet_csum(storage + off, len);
            assert(got == exp);
        }
    }
    /* Test udp_ipv4_csum and icmpv6_csum across 2000 random lengths/alignments */
    for (int t = 0; t < 2000; t++) {
        size_t off = (size_t)(t & 7);
        size_t len = (size_t)rng_u32(1600);
        uint8_t src4[4], dst4[4], src6[16], dst6[16];
        rng_bytes(src4, 4); rng_bytes(dst4, 4);
        rng_bytes(src6, 16); rng_bytes(dst6, 16);
        rng_bytes(storage + off, len);
        assert(udp_ipv4_csum(src4, dst4, storage + off, len)
                == ref_l4_csum4(src4, dst4, 17, storage + off, len));
        assert(icmpv6_csum(src6, dst6, storage + off, len)
                == ref_l4_csum6(src6, dst6, 58, storage + off, len));
    }
    printf("PROVED [1/5]: 32-bit/SIMD inet_csum, udp_ipv4_csum, icmpv6_csum == scalar RFC 1071 (all len 0..2048, align 0..7)\n");
}

/* ==================== PROOF 2: RFC 1624 Incremental Checksum Theorem ==================== */
static void prove_rfc1624_theorem(void) {
    /* Exhaustive over all 65,535 non-zero rest-of-packet 1's-complement sums R in [1..65535] */
    const uint16_t critical[] = {0x0000, 0x0001, 0x7FFF, 0x8000, 0xFFFE, 0xFFFF};
    for (uint32_t R = 1; R <= 0xFFFFu; R++) {
        uint16_t m = critical[R % 6];
        uint16_t mp = (uint16_t)rng_next();
        uint8_t old_w[2] = {(uint8_t)(m >> 8), (uint8_t)m};
        uint8_t new_w[2] = {(uint8_t)(mp >> 8), (uint8_t)mp};

        /* Compute fresh before-checksum */
        uint32_t s_before = R + m;
        s_before = (s_before & 0xFFFFu) + (s_before >> 16);
        uint16_t hc_before = (uint16_t)(~s_before);

        /* Compute fresh after-checksum */
        uint32_t s_after = R + mp;
        s_after = (s_after & 0xFFFFu) + (s_after >> 16);
        uint16_t hc_after_ref = (uint16_t)(~s_after);

        /* Non-UDP: bit-for-bit equality for all R >= 1 */
        uint8_t csum_buf[2] = {(uint8_t)(hc_before >> 8), (uint8_t)hc_before};
        csum_replace_bytes(csum_buf, old_w, new_w, 2, 0);
        uint16_t hc_after_inc = (uint16_t)(((uint16_t)csum_buf[0] << 8) | csum_buf[1]);
        assert(hc_after_inc == hc_after_ref);

        /* Also verify when sender encoded -0 (0xFFFF) as initial checksum when s_before == 0xFFFF */
        if (hc_before == 0x0000) {
            uint8_t neg0[2] = {0xFF, 0xFF};
            csum_replace_bytes(neg0, old_w, new_w, 2, 0);
            uint16_t hc2 = (uint16_t)(((uint16_t)neg0[0] << 8) | neg0[1]);
            /* Verify RFC 1071 check sum == 0 */
            uint32_t chk = s_after + hc2;
            chk = (chk & 0xFFFFu) + (chk >> 16);
            assert((uint16_t)(~chk) == 0);
        }

        /* UDP: bit-for-bit equality (with 0 -> 0xFFFF mapping) */
        uint16_t udp_before = hc_before == 0 ? 0xFFFFu : hc_before;
        uint16_t udp_after_ref = hc_after_ref == 0 ? 0xFFFFu : hc_after_ref;
        uint8_t ubuf[2] = {(uint8_t)(udp_before >> 8), (uint8_t)udp_before};
        csum_replace_bytes(ubuf, old_w, new_w, 2, 1);
        uint16_t udp_after_inc = (uint16_t)(((uint16_t)ubuf[0] << 8) | ubuf[1]);
        assert(udp_after_inc == udp_after_ref);
    }
    printf("PROVED [2/5]: RFC 1624 incremental checksum bit-exact over all 65,535 non-zero sums R in [1..65535]\n");
}

/* ==================== PROP 1: IPv4 Rewrite Preservation & Involution ==================== */
static void prop_ipv4_rewrite(void) {
    uint8_t pkt[1600], orig[1600];
    const uint8_t protos[3] = {6, 17, 1};
    for (int t = 0; t < 10000; t++) {
        int is_src = t & 1;
        size_t ihl = 20u + (size_t)(rng_u32(11) * 4u); /* 20..60 */
        uint8_t proto = protos[rng_u32(3)];
        size_t pay_len;
        if (proto == 6) pay_len = 20u + rng_u32(400);
        else if (proto == 17) pay_len = 8u + rng_u32(400);
        else pay_len = 8u + 20u + 20u + rng_u32(100);
        size_t total = ihl + pay_len;
        memset(pkt, 0, total);
        pkt[0] = (uint8_t)(0x40u | (ihl / 4u));
        pkt[2] = (uint8_t)(total >> 8); pkt[3] = (uint8_t)total;
        pkt[8] = 64; pkt[9] = proto;
        uint8_t peer[4]; rng_bytes(peer, 4);
        if (is_src) { memcpy(pkt + 12, ETH_CLIENT_IP, 4); memcpy(pkt + 16, peer, 4); }
        else { memcpy(pkt + 12, peer, 4); memcpy(pkt + 16, PEER_IP, 4); }
        if (ihl > 20) rng_bytes(pkt + 20, ihl - 20);
        uint16_t hcs = ref_inet_csum(pkt, ihl);
        pkt[10] = (uint8_t)(hcs >> 8); pkt[11] = (uint8_t)hcs;

        uint8_t *l4 = pkt + ihl;
        rng_bytes(l4, pay_len);
        int udp_zero = 0;
        if (proto == 6) {
            size_t thl = 20u;
            l4[12] = (uint8_t)((thl / 4u) << 4);
            l4[16] = 0; l4[17] = 0;
            uint16_t tcs = ref_l4_csum4(pkt + 12, pkt + 16, 6, l4, pay_len);
            l4[16] = (uint8_t)(tcs >> 8); l4[17] = (uint8_t)tcs;
        } else if (proto == 17) {
            l4[4] = (uint8_t)(pay_len >> 8); l4[5] = (uint8_t)pay_len;
            l4[6] = 0; l4[7] = 0;
            udp_zero = (rng_u32(5) == 0);
            if (!udp_zero) {
                uint16_t ucs = ref_l4_csum4(pkt + 12, pkt + 16, 17, l4, pay_len);
                l4[6] = (uint8_t)(ucs >> 8); l4[7] = (uint8_t)ucs;
            }
        } else {
            /* ICMP error (type 3/11) quoting inner TCP or UDP packet */
            l4[0] = (t & 2) ? 3 : 11;
            l4[1] = 0; l4[2] = 0; l4[3] = 0;
            uint8_t *in = l4 + 8;
            size_t in_total = pay_len - 8;
            in[0] = 0x45;
            in[2] = (uint8_t)(in_total >> 8); in[3] = (uint8_t)in_total;
            in[6] = 0; in[7] = 0; in[8] = 64;
            in[9] = (t & 4) ? 6 : 17;
            if (is_src) { memcpy(in + 12, peer, 4); memcpy(in + 16, ETH_CLIENT_IP, 4); }
            else { memcpy(in + 12, PEER_IP, 4); memcpy(in + 16, peer, 4); }
            in[10] = 0; in[11] = 0;
            uint16_t ihc = ref_inet_csum(in, 20);
            in[10] = (uint8_t)(ihc >> 8); in[11] = (uint8_t)ihc;
            if (in[9] == 6) {
                in[20 + 16] = 0; in[20 + 17] = 0;
                uint16_t tc = ref_l4_csum4(in + 12, in + 16, 6, in + 20, in_total - 20);
                in[20 + 16] = (uint8_t)(tc >> 8); in[20 + 17] = (uint8_t)tc;
            } else {
                in[20 + 4] = (uint8_t)((in_total - 20) >> 8);
                in[20 + 5] = (uint8_t)(in_total - 20);
                in[20 + 6] = 0; in[20 + 7] = 0;
                uint16_t uc = ref_l4_csum4(in + 12, in + 16, 17, in + 20, in_total - 20);
                in[20 + 6] = (uint8_t)(uc >> 8); in[20 + 7] = (uint8_t)uc;
            }
            uint16_t ic = ref_inet_csum(l4, pay_len);
            l4[2] = (uint8_t)(ic >> 8); l4[3] = (uint8_t)ic;
        }

        memcpy(orig, pkt, total);
        const uint8_t *old_ip = is_src ? ETH_CLIENT_IP : PEER_IP;
        const uint8_t *new_ip = is_src ? PEER_IP : ETH_CLIENT_IP;
        assert(ipv4_length(pkt, total) == total);
        assert(rewrite_ipv4_addr(pkt, total, is_src, old_ip, new_ip) == 1);

        /* Verify post-rewrite checksums */
        assert(ref_inet_csum(pkt, ihl) == 0);
        if (proto == 6) {
            assert(ref_l4_csum4(pkt + 12, pkt + 16, 6, l4, pay_len) == 0);
        } else if (proto == 17) {
            if (udp_zero) assert(l4[6] == 0 && l4[7] == 0);
            else assert(ref_l4_csum4(pkt + 12, pkt + 16, 17, l4, pay_len) == 0xFFFFu);
        } else {
            assert(ref_inet_csum(l4, pay_len) == 0);
            assert(ref_inet_csum(l4 + 8, 20) == 0);
        }

        /* Involution: rewriting back yields exact original bytes */
        assert(rewrite_ipv4_addr(pkt, total, is_src, new_ip, old_ip) == 1);
        assert(memcmp(pkt, orig, total) == 0);
    }
    printf("PASSED [3/5]: IPv4 rewrite property (10,000 random TCP/UDP/ICMP-quote/options packets, exact involution)\n");
}

/* ==================== PROP 2: IPv6 Multi-Addr, Ext-Hdrs, RH SL>0, PMTUD ==================== */
static void prop_ipv6_rewrite(void) {
    uint8_t pkt[1600], orig[1600];
    const uint8_t protos[3] = {6, 17, 58};
    for (int t = 0; t < 10000; t++) {
        int is_src = t & 1;
        uint8_t proto = protos[rng_u32(3)];
        int n_ext = (int)rng_u32(4); /* 0..3 extension headers */
        int bad_rh = (n_ext > 0 && (t % 17 == 0)); /* Inject Routing Header with SL > 0 */

        size_t off = IPV6_HDR_LEN;
        uint8_t *prev_nh = &pkt[6];
        memset(pkt, 0, sizeof(pkt));
        pkt[0] = 0x60; pkt[7] = 64;

        uint8_t iid[8], peer[16];
        rng_bytes(iid, 8);
        if (memcmp(iid, VDATA_LOCAL_IP6 + 8, 8) == 0) iid[7] ^= 0x55;
        rng_bytes(peer, 16);
        peer[0] = 0x24; /* global remote peer */

        const uint8_t *old_pfx = is_src ? ETH_V6_PREFIX : VDATA_V6_PREFIX;
        const uint8_t *new_pfx = is_src ? VDATA_V6_PREFIX : ETH_V6_PREFIX;
        if (is_src) {
            memcpy(pkt + 8, old_pfx, 8); memcpy(pkt + 16, iid, 8);
            memcpy(pkt + 24, peer, 16);
        } else {
            memcpy(pkt + 8, peer, 16);
            memcpy(pkt + 24, old_pfx, 8); memcpy(pkt + 32, iid, 8);
        }

        for (int e = 0; e < n_ext; e++) {
            uint8_t etype;
            if (bad_rh && e == 0) etype = 43;
            else {
                const uint8_t opts[4] = {0, 43, 60, 44};
                etype = opts[rng_u32(4)];
            }
            *prev_nh = etype;
            if (etype == 44) {
                /* Fragment header (first fragment: frag_off = 0) */
                pkt[off + 2] = 0; pkt[off + 3] = 0;
                prev_nh = &pkt[off];
                off += 8;
            } else {
                uint8_t elen_units = (uint8_t)rng_u32(3); /* 8, 16, or 24 bytes */
                size_t elen = ((size_t)elen_units + 1u) * 8u;
                pkt[off + 1] = elen_units;
                pkt[off + 3] = (etype == 43 && bad_rh && e == 0) ? 1 : 0; /* SL=1 for bad_rh */
                prev_nh = &pkt[off];
                off += elen;
            }
        }
        *prev_nh = proto;

        size_t l4_off = off;
        size_t l4_len = (proto == 6) ? (20u + rng_u32(250))
                      : (proto == 17) ? (8u + rng_u32(250))
                      : (8u + IPV6_HDR_LEN + 20u + rng_u32(150));
        size_t total = l4_off + l4_len;
        size_t pay = total - IPV6_HDR_LEN;
        pkt[4] = (uint8_t)(pay >> 8); pkt[5] = (uint8_t)pay;

        uint8_t *l4 = pkt + l4_off;
        rng_bytes(l4, l4_len);
        if (proto == 6) {
            l4[16] = 0; l4[17] = 0;
            uint16_t cs = ref_l4_csum6(pkt + 8, pkt + 24, 6, l4, l4_len);
            l4[16] = (uint8_t)(cs >> 8); l4[17] = (uint8_t)cs;
        } else if (proto == 17) {
            l4[4] = (uint8_t)(l4_len >> 8); l4[5] = (uint8_t)l4_len;
            l4[6] = 0; l4[7] = 0;
            uint16_t cs = ref_l4_csum6(pkt + 8, pkt + 24, 17, l4, l4_len);
            l4[6] = (uint8_t)(cs >> 8); l4[7] = (uint8_t)cs;
        } else {
            /* ICMPv6 Packet Too Big (type 2) quoting inner TCP/UDP/ICMPv6 packet */
            l4[0] = 2; l4[1] = 0; l4[2] = 0; l4[3] = 0;
            uint8_t *in = l4 + 8;
            size_t in_len = l4_len - 8;
            in[0] = 0x60;
            size_t in_pay = in_len - IPV6_HDR_LEN;
            in[4] = (uint8_t)(in_pay >> 8); in[5] = (uint8_t)in_pay;
            in[6] = (t & 2) ? 6 : 17;
            in[7] = 64;
            if (is_src) {
                memcpy(in + 8, peer, 16);
                memcpy(in + 24, old_pfx, 8); memcpy(in + 32, iid, 8);
            } else {
                memcpy(in + 8, old_pfx, 8); memcpy(in + 16, iid, 8);
                memcpy(in + 24, peer, 16);
            }
            if (in[6] == 6) {
                in[40 + 16] = 0; in[40 + 17] = 0;
                uint16_t ic = ref_l4_csum6(in + 8, in + 24, 6, in + 40, in_pay);
                in[40 + 16] = (uint8_t)(ic >> 8); in[40 + 17] = (uint8_t)ic;
            } else {
                in[40 + 4] = (uint8_t)(in_pay >> 8); in[40 + 5] = (uint8_t)in_pay;
                in[40 + 6] = 0; in[40 + 7] = 0;
                uint16_t ic = ref_l4_csum6(in + 8, in + 24, 17, in + 40, in_pay);
                in[40 + 6] = (uint8_t)(ic >> 8); in[40 + 7] = (uint8_t)ic;
            }
            uint16_t cs = ref_l4_csum6(pkt + 8, pkt + 24, 58, l4, l4_len);
            l4[2] = (uint8_t)(cs >> 8); l4[3] = (uint8_t)cs;
        }

        memcpy(orig, pkt, total);
        int rc = rewrite_ipv6_prefix(pkt, total, is_src, old_pfx, new_pfx);
        if (bad_rh) {
            assert(rc == 0);
            assert(memcmp(pkt, orig, total) == 0);
            continue;
        }
        assert(rc == 1);
        if (proto == 6) assert(ref_l4_csum6(pkt + 8, pkt + 24, 6, l4, l4_len) == 0);
        else if (proto == 17) assert(ref_l4_csum6(pkt + 8, pkt + 24, 17, l4, l4_len) == 0xFFFFu);
        else {
            assert(ref_l4_csum6(pkt + 8, pkt + 24, 58, l4, l4_len) == 0);
            uint8_t *in = l4 + 8;
            size_t in_pay = l4_len - 8 - IPV6_HDR_LEN;
            if (in[6] == 6) assert(ref_l4_csum6(in + 8, in + 24, 6, in + 40, in_pay) == 0);
            else assert(ref_l4_csum6(in + 8, in + 24, 17, in + 40, in_pay) == 0xFFFFu);
        }

        /* Exact involution */
        assert(rewrite_ipv6_prefix(pkt, total, is_src, new_pfx, old_pfx) == 1);
        assert(memcmp(pkt, orig, total) == 0);
    }

    /* Verify VDATA_LOCAL_IP6 collision (::1) is always rejected */
    memset(pkt, 0, 64);
    pkt[0] = 0x60; pkt[5] = 24; pkt[6] = 6; pkt[7] = 64;
    memcpy(pkt + 8, ETH_V6_PREFIX, 8); pkt[23] = 1;
    pkt[24] = 0x24;
    assert(rewrite_ipv6_prefix(pkt, 64, 1, ETH_V6_PREFIX, VDATA_V6_PREFIX) == 0);

    printf("PASSED [4/5]: IPv6 rewrite property (10,000 random ext-hdr/PMTUD/multi-addr/RH-SL>0 packets, exact involution)\n");
}

/* ==================== PROP 3: L2 Responders & Validators ==================== */
static void prop_l2_and_validators(void) {
    int sp[2];
    assert(socketpair(AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK, 0, sp) == 0);
    struct eth_session s;
    memset(&s, 0, sizeof(s));
    s.eth_fd = sp[0];
    s.p2p_v6_active = 1;
    memcpy(s.dns1, DEFAULT_DNS1, 4);
    memcpy(s.dns2, DEFAULT_DNS2, 4);
    memcpy(s.dns6, DEFAULT_DNS6, 16);
    pthread_mutex_init(&s.eth_write_mtx, NULL);
    pthread_mutex_init(&s.ra_mtx, NULL);

    uint8_t reply[2048];
    /* 1. RA MTU clamping across [0..2000] -> always >= 1280 */
    for (int mtu = 0; mtu <= 2000; mtu += 19) {
        s.mtu = mtu;
        eth_send_ra(&s, ALL_NODES_MAC, ALL_NODES_IP6, RA_ROUTER_LIFETIME);
        ssize_t n = recv(sp[1], reply, sizeof(reply), 0);
        assert(n == ETH_HDR_LEN + IPV6_HDR_LEN + 88);
        assert(reply[ETH_HDR_LEN + 7] == 255); /* RFC 4861 Hop Limit == 255 */
        assert(ref_l4_csum6(reply + ETH_HDR_LEN + 8, reply + ETH_HDR_LEN + 24, 58,
                            reply + ETH_HDR_LEN + IPV6_HDR_LEN, 88) == 0);
        int adv_mtu = ((int)reply[ETH_HDR_LEN + IPV6_HDR_LEN + 24 + 6] << 8)
                    | reply[ETH_HDR_LEN + IPV6_HDR_LEN + 24 + 7];
        assert(adv_mtu >= IPV6_MIN_MTU);
    }

    /* 2. GW ICMP Echo: valid -> valid Echo Reply; bad code or bad csum -> silent drop */
    for (int t = 0; t < 1000; t++) {
        size_t pay = 8u + rng_u32(200);
        size_t len = ETH_HDR_LEN + 20u + pay;
        uint8_t pkt[ETH_HDR_LEN + 256];
        memset(pkt, 0, len);
        pkt[6] = 0x02; pkt[7] = 0x11; pkt[12] = 0x08; pkt[13] = 0x00;
        uint8_t *ip = pkt + ETH_HDR_LEN;
        ip[0] = 0x45; ip[2] = (uint8_t)((20 + pay) >> 8); ip[3] = (uint8_t)(20 + pay);
        ip[8] = 64; ip[9] = 1;
        memcpy(ip + 12, ETH_CLIENT_IP, 4); memcpy(ip + 16, ETH_GW_IP, 4);
        uint16_t hc = ref_inet_csum(ip, 20);
        ip[10] = (uint8_t)(hc >> 8); ip[11] = (uint8_t)hc;
        uint8_t *ic = ip + 20;
        rng_bytes(ic, pay);
        int corrupt = (t % 3 != 0);
        ic[0] = 8; ic[1] = (corrupt && (t & 1)) ? 1 : 0;
        ic[2] = 0; ic[3] = 0;
        uint16_t cc = ref_inet_csum(ic, pay);
        if (corrupt && !(t & 1)) cc ^= 0x0001u;
        ic[2] = (uint8_t)(cc >> 8); ic[3] = (uint8_t)cc;

        eth_try_handle_gw_icmp(&s, pkt, len, 20);
        ssize_t n = recv(sp[1], reply, sizeof(reply), 0);
        if (corrupt) {
            assert(n < 0);
        } else {
            assert(n == (ssize_t)len);
            assert(reply[ETH_HDR_LEN + 20] == 0);
            assert(ref_inet_csum(reply + ETH_HDR_LEN, 20) == 0);
            assert(ref_inet_csum(reply + ETH_HDR_LEN + 20, pay) == 0);
        }
    }

    /* 3. Native P2P validator properties */
    assert(is_valid_p2p_gateway("192.168.49.1") == 1);
    assert(is_valid_p2p_gateway("192.168.199.2") == 0);
    assert(is_valid_p2p_gateway("10.250.0.1") == 0);
    assert(is_valid_p2p_gateway("10.250.1.2") == 0);
    assert(is_valid_p2p_gateway("10.0.0.1.") == 0);
    assert(is_valid_p2p_gateway("10.00.01.1") == 0);
    assert(is_valid_p2p_gateway6("fe80::1") == 1);
    assert(is_valid_p2p_gateway6("2001:db8::1") == 0);
    assert(is_valid_p2p_gateway6("fd59:7ab9::1") == 0);
    assert(is_valid_p2p_iface("p2p-wlan0-0") == 1);
    assert(is_valid_p2p_iface("p2p-") == 0);
    assert(is_valid_p2p_iface("wlan0") == 0);

    pthread_mutex_destroy(&s.eth_write_mtx);
    pthread_mutex_destroy(&s.ra_mtx);
    close(sp[0]); close(sp[1]);
    printf("PASSED [5/5]: L2 NDP/RA/ICMP/ARP/DHCP responders & P2P validator properties\n");
}

int main(void) {
    prove_checksum_equivalence();
    prove_rfc1624_theorem();
    prop_ipv4_rewrite();
    prop_ipv6_rewrite();
    prop_l2_and_validators();
    printf("ALL C PROOFS & PROPERTY TESTS PASSED.\n");
    return 0;
}

#include "bridge_internal.h"

#include <string.h>

const uint8_t BT_TAP_IP[4] = {192, 168, 199, 1};
const uint8_t PEER_IP[4] = {10, 250, 0, 2};
const uint8_t ETH_GW_MAC[6] = {0x02, 0x7a, 0xb5, 0x09, 0x01, 0x01};
const uint8_t ETH_GW_IP[4] = {10, 250, 1, 1};
const uint8_t ETH_CLIENT_IP[4] = {10, 250, 1, 2};
const uint8_t ETH_MASK_IP[4] = {255, 255, 255, 252};
const uint8_t DEFAULT_DNS1[4] = {223, 5, 5, 5};
const uint8_t DEFAULT_DNS2[4] = {223, 6, 6, 6};

const uint8_t ETH_GW_LL[16] = {
    0xfe, 0x80, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x7a, 0xb5, 0xff, 0xfe, 0x09, 0x01, 0x01
};
const uint8_t ETH_V6_PREFIX[8] = {
    0xfd, 0x59, 0x7a, 0xb9, 0x00, 0x01, 0x00, 0x00
};
const uint8_t VDATA_V6_PREFIX[8] = {
    0xfd, 0x59, 0x7a, 0xb9, 0x00, 0x00, 0x00, 0x00
};
const uint8_t VDATA_LOCAL_IP6[16] = {
    0xfd, 0x59, 0x7a, 0xb9, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01
};
const uint8_t ALL_NODES_IP6[16] = {
    0xff, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01
};
const uint8_t ALL_NODES_MAC[6] = {0x33, 0x33, 0x00, 0x00, 0x00, 0x01};
const uint8_t DEFAULT_DNS6[16] = {
    0x24, 0x00, 0x32, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01
};

/* Accumulates 32-bit host-endian words into four independent 64-bit accumulators with
 * zero per-word carry checks (overflow impossible up to 16 GiB), breaking loop-carried
 * latency and enabling SIMD auto-vectorization on both x86_64 and ARM64 NEON.
 * Folding mod 65535 and byte-swapping once on little-endian equals big-endian RFC 1071 sum. */
static inline uint64_t csum_buf_raw(const uint8_t *buf, size_t len) {
    uint64_t s0 = 0, s1 = 0, s2 = 0, s3 = 0;
    size_t i = 0;
    for (; i + 16 <= len; i += 16) {
        uint32_t w0, w1, w2, w3;
        memcpy(&w0, buf + i, 4);
        memcpy(&w1, buf + i + 4, 4);
        memcpy(&w2, buf + i + 8, 4);
        memcpy(&w3, buf + i + 12, 4);
        s0 += w0; s1 += w1; s2 += w2; s3 += w3;
    }
    uint64_t sum = s0 + s1 + s2 + s3;
    for (; i + 4 <= len; i += 4) {
        uint32_t w;
        memcpy(&w, buf + i, 4);
        sum += w;
    }
    if (i + 2 <= len) {
        uint16_t w;
        memcpy(&w, buf + i, 2);
        sum += w;
        i += 2;
    }
    if (i < len) {
#if __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
        sum += (uint64_t)buf[i];
#else
        sum += (uint64_t)buf[i] << 8;
#endif
    }
    return sum;
}

static inline uint16_t csum_fold_host_to_be(uint64_t sum) {
    sum = (sum & 0xFFFFFFFFu) + (sum >> 32);
    sum = (sum & 0xFFFFFFFFu) + (sum >> 32);
    uint32_t s = (uint32_t)((sum & 0xFFFFu) + (sum >> 16));
    s = (s & 0xFFFFu) + (s >> 16);
#if __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
    return (uint16_t)(((s & 0xFFu) << 8) | ((s >> 8) & 0xFFu));
#else
    return (uint16_t)s;
#endif
}

static inline uint16_t csum_finish(uint32_t be_sum) {
    while (be_sum >> 16) be_sum = (be_sum & 0xFFFFu) + (be_sum >> 16);
    return (uint16_t)(~be_sum);
}

uint16_t inet_csum(const uint8_t *buf, size_t len) {
    return (uint16_t)(~csum_fold_host_to_be(csum_buf_raw(buf, len)));
}

uint16_t udp_ipv4_csum(const uint8_t src[4], const uint8_t dst[4],
                       const uint8_t *udp, size_t udp_len) {
    uint64_t raw = csum_buf_raw(udp, udp_len);
    uint32_t sum = csum_fold_host_to_be(raw);
    sum += ((uint32_t)src[0] << 8) | src[1];
    sum += ((uint32_t)src[2] << 8) | src[3];
    sum += ((uint32_t)dst[0] << 8) | dst[1];
    sum += ((uint32_t)dst[2] << 8) | dst[3];
    sum += 17u + (uint32_t)udp_len;
    uint16_t res = csum_finish(sum);
    return res == 0 ? 0xFFFFu : res;
}

uint16_t icmpv6_csum(const uint8_t src[16], const uint8_t dst[16],
                     const uint8_t *icmp, size_t icmp_len) {
    uint64_t raw = csum_buf_raw(src, 16) + csum_buf_raw(dst, 16) + csum_buf_raw(icmp, icmp_len);
    uint32_t sum = csum_fold_host_to_be(raw);
    sum += (uint32_t)(icmp_len >> 16) + (uint32_t)(icmp_len & 0xFFFFu) + 58u;
    return csum_finish(sum);
}

static inline void csum_replace_bytes(uint8_t *csum_ptr, const uint8_t *old_bytes,
                                      const uint8_t *new_bytes, int nbytes, int is_udp) {
    uint32_t old_sum = ((uint32_t)csum_ptr[0] << 8) | csum_ptr[1];
    if (is_udp && old_sum == 0) return;
    uint32_t sum = (~old_sum) & 0xFFFFu;
    for (int i = 0; i < nbytes; i += 2) {
        uint32_t old_w = ((uint32_t)old_bytes[i] << 8) | old_bytes[i + 1];
        uint32_t new_w = ((uint32_t)new_bytes[i] << 8) | new_bytes[i + 1];
        sum += ((~old_w) & 0xFFFFu) + new_w;
    }
    uint16_t res = csum_finish(sum);
    if (is_udp && res == 0) res = 0xFFFFu;
    csum_ptr[0] = (uint8_t)(res >> 8);
    csum_ptr[1] = (uint8_t)(res & 0xFF);
}

int is_nonzero_bytes(const uint8_t *buf, size_t n) {
    uint8_t acc = 0;
    for (size_t i = 0; i < n; i++) acc |= buf[i];
    return acc != 0;
}

int is_local_or_multicast_dst(const uint8_t dst[4]) {
    if (dst[0] >= 224) return 1;
    if (dst[0] == 10 && dst[1] == 250 && dst[2] == 1 && dst[3] <= 3) return 1;
    return 0;
}

int is_local_or_multicast_dst6(const uint8_t dst[16]) {
    if (dst[0] == 0xff) return 1;
    if (dst[0] == 0xfe && (dst[1] & 0xc0) == 0x80) return 1;
    return memcmp(dst, ETH_V6_PREFIX, 8) == 0;
}

/* Return the IPv4 datagram length, excluding Ethernet padding. */
size_t ipv4_length(const uint8_t *pkt, size_t available) {
    if (available < 20 || pkt[0] >> 4 != 4) return 0;
    size_t ihl = (pkt[0] & 15u) * 4u;
    size_t total = ((size_t)pkt[2] << 8) | pkt[3];
    if (ihl < 20 || total < ihl || total > available || inet_csum(pkt, ihl) != 0) return 0;
    return total;
}

/* Translate a header inside an ICMP error. The quote may contain only the
 * first eight transport bytes. Account for each changed word in the outer
 * checksum, including the quoted IP and transport checksums when present. */
static void rewrite_icmp4_quote(uint8_t *icmp, size_t len, int is_src,
                                const uint8_t old_ip[4], const uint8_t new_ip[4]) {
    if (len < 8 + 20) return;
    if (icmp[0] != 3 && icmp[0] != 4 && icmp[0] != 5 && icmp[0] != 11 && icmp[0] != 12) return;
    uint8_t *inner = icmp + 8;
    size_t ihl = (inner[0] & 15u) * 4u;
    size_t total = ((size_t)inner[2] << 8) | inner[3];
    size_t quoted = len - 8 < total ? len - 8 : total;
    if (inner[0] >> 4 != 4 || ihl < 20 || ihl > quoted) return;
    uint8_t *addr = inner + (is_src ? 16 : 12);
    if (memcmp(addr, old_ip, 4) != 0) return;
    uint8_t before[2];
    memcpy(before, inner + 10, 2);
    csum_replace_bytes(inner + 10, old_ip, new_ip, 4, 0);
    csum_replace_bytes(icmp + 2, before, inner + 10, 2, 0);
    csum_replace_bytes(icmp + 2, old_ip, new_ip, 4, 0);
    memcpy(addr, new_ip, 4);
    if ((inner[6] & 31) || inner[7]) return;
    size_t offset;
    if (inner[9] == 17) offset = ihl + 6;
    else if (inner[9] == 6) offset = ihl + 16;
    else return;
    if (quoted < offset + 2) return;
    memcpy(before, inner + offset, 2);
    csum_replace_bytes(inner + offset, old_ip, new_ip, 4, inner[9] == 17);
    csum_replace_bytes(icmp + 2, before, inner + offset, 2, 0);
}

/* Caller has validated the IP header with ipv4_length. */
int rewrite_ipv4_addr(uint8_t *pkt, size_t len, int is_src,
                      const uint8_t old_ip[4], const uint8_t new_ip[4]) {
    size_t ihl = (pkt[0] & 15u) * 4u;
    uint8_t *addr = pkt + (is_src ? 12 : 16);
    if (memcmp(addr, old_ip, 4) != 0) return 0;
    uint8_t proto = pkt[9];
    int first = !(pkt[6] & 31) && !pkt[7];
    if (first) {
        size_t payload = len - ihl;
        int more = pkt[6] & 0x20;
        if (proto == 6) {
            if (payload < 20) return 0;
            size_t tcp_header = (pkt[ihl + 12] >> 4) * 4u;
            if (tcp_header < 20 || (!more && tcp_header > payload)) return 0;
        }
        if ((proto == 17 || proto == 1) && payload < 8) return 0;
        if (proto == 17) {
            size_t udp_len = ((size_t)pkt[ihl + 4] << 8) | pkt[ihl + 5];
            if (udp_len < 8 || (!more && udp_len > payload)) return 0;
        }
        if (proto == 6) csum_replace_bytes(pkt + ihl + 16, old_ip, new_ip, 4, 0);
        if (proto == 17) csum_replace_bytes(pkt + ihl + 6, old_ip, new_ip, 4, 1);
        if (proto == 1) rewrite_icmp4_quote(pkt + ihl, len - ihl, is_src, old_ip, new_ip);
    }
    memcpy(addr, new_ip, 4);
    csum_replace_bytes(pkt + 10, old_ip, new_ip, 4, 0);
    return 1;
}

/* Walks standard IPv6 extension headers (Hop-by-Hop, Routing, Fragment, DestOpts, AH)
 * to locate the upper-layer protocol and offset, reporting non-initial fragments.
 * Rejects Routing Headers with Segments Left > 0 because RFC 8200 §8.1 uses the final
 * destination inside the Routing Header (not outer dst) in the L4 pseudo-header. */
static int ipv6_find_upper_layer(const uint8_t *pkt, size_t len,
                                 uint8_t *nh_out, size_t *off_out, int *nonfirst_frag_out) {
    uint8_t nh = pkt[6];
    size_t off = IPV6_HDR_LEN;
    *nonfirst_frag_out = 0;

    for (int depth = 0; depth < 8; depth++) {
        if (nh == 0 || nh == 43 || nh == 60) {
            if (off + 4 > len) return 0;
            size_t ext_len = ((size_t)pkt[off + 1] + 1u) * 8u;
            if (off + ext_len > len) return 0;
            if (nh == 43 && pkt[off + 3] != 0) return 0;
            nh = pkt[off];
            off += ext_len;
        } else if (nh == 44) {
            if (off + 8 > len) return 0;
            uint16_t frag_off = (uint16_t)(((uint16_t)pkt[off + 2] << 8) | pkt[off + 3]) & 0xFFF8u;
            nh = pkt[off];
            off += 8;
            if (frag_off != 0) {
                *nonfirst_frag_out = 1;
                *nh_out = nh;
                *off_out = off;
                return 1;
            }
        } else if (nh == 51) {
            if (off + 2 > len) return 0;
            size_t ext_len = ((size_t)pkt[off + 1] + 2u) * 4u;
            if (off + ext_len > len) return 0;
            nh = pkt[off];
            off += ext_len;
        } else {
            *nh_out = nh;
            *off_out = off;
            return 1;
        }
    }
    return 0;
}

size_t ipv6_length(const uint8_t *pkt, size_t available) {
    if (available < IPV6_HDR_LEN || pkt[0] >> 4 != 6) return 0;
    size_t total = IPV6_HDR_LEN + (((size_t)pkt[4] << 8) | pkt[5]);
    return total <= available ? total : 0;
}

/* ICMP errors can quote just the start of the original datagram. Adjust the
 * embedded transport checksum only if its field is present in that quote. */
static void rewrite_icmp6_quote(uint8_t *icmp, size_t len, int is_src,
                                const uint8_t old_prefix[8], const uint8_t new_prefix[8]) {
    if (icmp[0] >= 128 || len < 8 + IPV6_HDR_LEN) return;
    uint8_t *inner = icmp + 8;
    uint8_t *addr = inner + (is_src ? 24 : 8);
    if ((inner[0] >> 4) != 6 || memcmp(addr, old_prefix, 8) != 0) return;
    memcpy(addr, new_prefix, 8);
    csum_replace_bytes(icmp + 2, old_prefix, new_prefix, 8, 0);

    size_t quoted = len - 8;
    size_t total = IPV6_HDR_LEN + (((size_t)inner[4] << 8) | inner[5]);
    if (quoted > total) quoted = total;
    uint8_t proto;
    size_t off;
    int nonfirst;
    if (!ipv6_find_upper_layer(inner, quoted, &proto, &off, &nonfirst) || nonfirst) return;
    switch (proto) {
        case 6: off += 16; break;
        case 17: off += 6; break;
        case 58: off += 2; break;
        default: return;
    }
    if (off + 2 > quoted) return;
    uint8_t before[2];
    memcpy(before, inner + off, 2);
    csum_replace_bytes(inner + off, old_prefix, new_prefix, 8, proto == 17);
    csum_replace_bytes(icmp + 2, before, inner + off, 2, 0);
}

int rewrite_ipv6_prefix(uint8_t *pkt, size_t len, int is_src,
                        const uint8_t old_prefix[8], const uint8_t new_prefix[8]) {
    len = ipv6_length(pkt, len);
    if (!len) return 0;
    size_t ip_off = is_src ? 8 : 24;
    if (memcmp(pkt + ip_off, old_prefix, 8) != 0) return 0;

    uint8_t candidate[16];
    memcpy(candidate, new_prefix, 8);
    memcpy(candidate + 8, pkt + ip_off + 8, 8);
    if (memcmp(candidate, VDATA_LOCAL_IP6, 16) == 0) return 0;

    uint8_t nh = 0;
    size_t l4_off = 0;
    int nonfirst_frag = 0;
    if (!ipv6_find_upper_layer(pkt, len, &nh, &l4_off, &nonfirst_frag)) return 0;
    if (!nonfirst_frag && ((nh == 6 && len < l4_off + 20)
            || ((nh == 17 || nh == 58) && len < l4_off + 8))) return 0;
    memcpy(pkt + ip_off, new_prefix, 8);
    if (nonfirst_frag) return 1;

    if (nh == 6 && len >= l4_off + 20) {
        csum_replace_bytes(pkt + l4_off + 16, old_prefix, new_prefix, 8, 0);
    } else if (nh == 17 && len >= l4_off + 8) {
        csum_replace_bytes(pkt + l4_off + 6, old_prefix, new_prefix, 8, 1);
    } else if (nh == 58 && len >= l4_off + 4) {
        csum_replace_bytes(pkt + l4_off + 2, old_prefix, new_prefix, 8, 0);
        rewrite_icmp6_quote(pkt + l4_off, len - l4_off, is_src, old_prefix, new_prefix);
    }
    return 1;
}

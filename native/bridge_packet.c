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

uint16_t inet_csum(const uint8_t *buf, size_t len) {
    uint32_t sum = 0;
    for (size_t i = 0; i + 1 < len; i += 2) {
        sum += ((uint32_t)buf[i] << 8) | buf[i + 1];
    }
    if (len & 1) sum += (uint32_t)buf[len - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    return (uint16_t)(~sum);
}

uint16_t udp_ipv4_csum(const uint8_t src[4], const uint8_t dst[4],
                       const uint8_t *udp, size_t udp_len) {
    uint32_t sum = 0;
    sum += ((uint32_t)src[0] << 8) | src[1];
    sum += ((uint32_t)src[2] << 8) | src[3];
    sum += ((uint32_t)dst[0] << 8) | dst[1];
    sum += ((uint32_t)dst[2] << 8) | dst[3];
    sum += 17u;
    sum += (uint32_t)udp_len;
    for (size_t i = 0; i + 1 < udp_len; i += 2) {
        sum += ((uint32_t)udp[i] << 8) | udp[i + 1];
    }
    if (udp_len & 1) sum += (uint32_t)udp[udp_len - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    uint16_t res = (uint16_t)(~sum);
    return res == 0 ? 0xFFFFu : res;
}

uint16_t icmpv6_csum(const uint8_t src[16], const uint8_t dst[16],
                     const uint8_t *icmp, size_t icmp_len) {
    uint32_t sum = 0;
    for (int i = 0; i < 16; i += 2) {
        sum += ((uint32_t)src[i] << 8) | src[i + 1];
        sum += ((uint32_t)dst[i] << 8) | dst[i + 1];
    }
    sum += (uint32_t)(icmp_len >> 16);
    sum += (uint32_t)(icmp_len & 0xFFFFu);
    sum += 58u;
    for (size_t i = 0; i + 1 < icmp_len; i += 2) {
        sum += ((uint32_t)icmp[i] << 8) | icmp[i + 1];
    }
    if (icmp_len & 1) sum += (uint32_t)icmp[icmp_len - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    return (uint16_t)(~sum);
}

static void csum_replace_bytes(uint8_t *csum_ptr, const uint8_t *old_bytes,
                               const uint8_t *new_bytes, int nbytes, int is_udp) {
    uint32_t old_sum = ((uint32_t)csum_ptr[0] << 8) | csum_ptr[1];
    if (is_udp && old_sum == 0) return;
    uint32_t sum = (~old_sum) & 0xFFFFu;
    for (int i = 0; i < nbytes; i += 2) {
        uint32_t old_w = ((uint32_t)old_bytes[i] << 8) | old_bytes[i + 1];
        uint32_t new_w = ((uint32_t)new_bytes[i] << 8) | new_bytes[i + 1];
        sum += ((~old_w) & 0xFFFFu) + new_w;
    }
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    uint16_t res = (uint16_t)(~sum);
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
    if (memcmp(dst, ETH_V6_PREFIX, 8) == 0) return 1;
    return 0;
}

void rewrite_ipv4_addr(uint8_t *pkt, size_t len, int is_src,
                       const uint8_t old_ip[4], const uint8_t new_ip[4]) {
    if (len < 20 || (pkt[0] >> 4) != 4) return;
    size_t ihl = (size_t)(pkt[0] & 0x0F) * 4;
    if (ihl < 20 || len < ihl) return;
    size_t ip_off = is_src ? 12 : 16;
    if (memcmp(pkt + ip_off, old_ip, 4) != 0) return;

    memcpy(pkt + ip_off, new_ip, 4);
    csum_replace_bytes(pkt + 10, old_ip, new_ip, 4, 0);

    uint16_t frag_off = (uint16_t)(((pkt[6] & 0x1F) << 8) | pkt[7]);
    if (frag_off != 0) return;

    uint8_t proto = pkt[9];
    if (proto == 6 && len >= ihl + 20) {
        csum_replace_bytes(pkt + ihl + 16, old_ip, new_ip, 4, 0);
    } else if (proto == 17 && len >= ihl + 8) {
        csum_replace_bytes(pkt + ihl + 6, old_ip, new_ip, 4, 1);
    }
}

/* Walks standard IPv6 extension headers (Hop-by-Hop, Routing, Fragment, DestOpts, AH)
 * to locate the upper-layer protocol and offset, reporting non-initial fragments. */
static int ipv6_find_upper_layer(const uint8_t *pkt, size_t len,
                                 uint8_t *nh_out, size_t *off_out, int *nonfirst_frag_out) {
    uint8_t nh = pkt[6];
    size_t off = IPV6_HDR_LEN;
    *nonfirst_frag_out = 0;

    for (int depth = 0; depth < 8; depth++) {
        if (nh == 0 || nh == 43 || nh == 60) {
            if (off + 2 > len) return 0;
            size_t ext_len = ((size_t)pkt[off + 1] + 1u) * 8u;
            if (off + ext_len > len) return 0;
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

int rewrite_ipv6_prefix(uint8_t *pkt, size_t len, int is_src,
                        const uint8_t old_prefix[8], const uint8_t new_prefix[8]) {
    if (len < IPV6_HDR_LEN || (pkt[0] >> 4) != 6) return 0;
    size_t ip_off = is_src ? 8 : 24;
    if (memcmp(pkt + ip_off, old_prefix, 8) != 0) return 0;

    uint8_t candidate[16];
    memcpy(candidate, new_prefix, 8);
    memcpy(candidate + 8, pkt + ip_off + 8, 8);
    if (memcmp(candidate, VDATA_LOCAL_IP6, 16) == 0) return 0;

    memcpy(pkt + ip_off, new_prefix, 8);

    uint8_t nh = 0;
    size_t l4_off = 0;
    int nonfirst_frag = 0;
    if (!ipv6_find_upper_layer(pkt, len, &nh, &l4_off, &nonfirst_frag) || nonfirst_frag) {
        return 1;
    }

    if (nh == 6 && len >= l4_off + 20) {
        csum_replace_bytes(pkt + l4_off + 16, old_prefix, new_prefix, 8, 0);
    } else if (nh == 17 && len >= l4_off + 8) {
        csum_replace_bytes(pkt + l4_off + 6, old_prefix, new_prefix, 8, 1);
    } else if (nh == 58 && len >= l4_off + 4) {
        csum_replace_bytes(pkt + l4_off + 2, old_prefix, new_prefix, 8, 0);
        /* For ICMPv6 Error messages (type < 128, e.g. Packet Too Big), also translate
         * the embedded original packet's IPv6 address and fold into outer ICMPv6 checksum. */
        if (pkt[l4_off] < 128 && len >= l4_off + 8 + IPV6_HDR_LEN) {
            uint8_t *inner = pkt + l4_off + 8;
            if ((inner[0] >> 4) == 6) {
                size_t inner_ip_off = is_src ? 24 : 8;
                if (memcmp(inner + inner_ip_off, old_prefix, 8) == 0) {
                    memcpy(inner + inner_ip_off, new_prefix, 8);
                    csum_replace_bytes(pkt + l4_off + 2, old_prefix, new_prefix, 8, 0);
                }
            }
        }
    }
    return 1;
}

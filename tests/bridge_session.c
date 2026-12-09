/* Regression test for native Ethernet (ETH2) handshake, ARP, DHCP, BT & P2P IPv4/IPv6 forwarding,
 * stateless multi-address IPv6 prefix translation, extension headers, ICMPv6 PMTUD, NDP checks,
 * MTU clamping, and RA withdrawal on route failure. */
#define _GNU_SOURCE
#define ROUTE_TIMEOUT_MS 1000
#include "../native/bridge_packet.c"
#include "../native/bridge_l2.c"
#define main bridge_main
#include "../native/tabs9_p2p_bridge.c"
#undef main
#include <assert.h>

static const uint8_t TEST_CLIENT_MAC[6] = {0x02, 0x11, 0x22, 0x33, 0x44, 0x55};
static const uint8_t REMOTE_IP[4] = {223, 5, 5, 5};
static const uint8_t TEST_CLIENT_IP6_A[16] = {
    0xfd, 0x59, 0x7a, 0xb9, 0x00, 0x01, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x42
};
static const uint8_t TEST_VDATA_IP6_A[16] = {
    0xfd, 0x59, 0x7a, 0xb9, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x42
};
static const uint8_t TEST_CLIENT_IP6_B[16] = {
    0xfd, 0x59, 0x7a, 0xb9, 0x00, 0x01, 0x00, 0x00,
    0xaa, 0xbb, 0xcc, 0xdd, 0x11, 0x22, 0x33, 0x99
};
static const uint8_t TEST_VDATA_IP6_B[16] = {
    0xfd, 0x59, 0x7a, 0xb9, 0x00, 0x00, 0x00, 0x00,
    0xaa, 0xbb, 0xcc, 0xdd, 0x11, 0x22, 0x33, 0x99
};
static const uint8_t REMOTE_IP6[16] = {
    0x24, 0x00, 0x32, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01
};

struct eth_test_ctx {
    int cfd;
    int eth_fd;
    const char *helper;
    uint8_t request[32];
};

static uint16_t udp_ipv6_csum(const uint8_t src[16], const uint8_t dst[16],
                              const uint8_t *udp, size_t udp_len) {
    uint32_t sum = 0;
    for (int i = 0; i < 16; i += 2) {
        sum += ((uint32_t)src[i] << 8) | src[i + 1];
        sum += ((uint32_t)dst[i] << 8) | dst[i + 1];
    }
    sum += (uint32_t)(udp_len >> 16);
    sum += (uint32_t)(udp_len & 0xFFFFu);
    sum += 17u;
    for (size_t i = 0; i + 1 < udp_len; i += 2) {
        sum += ((uint32_t)udp[i] << 8) | udp[i + 1];
    }
    if (udp_len & 1) sum += (uint32_t)udp[udp_len - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    uint16_t res = (uint16_t)(~sum);
    return res == 0 ? 0xFFFFu : res;
}

static void test_ipv6_ext_headers_and_icmpv6_err(void) {
    /* 1. Reject mapping that would collide with vdata0 local address fd59:7ab9::1 */
    uint8_t collide[IPV6_HDR_LEN + 8];
    memset(collide, 0, sizeof(collide));
    collide[0] = 0x60;
    collide[6] = 17;
    memcpy(collide + 8, ETH_V6_PREFIX, 8);
    collide[23] = 1; /* fd59:7ab9:1::1 -> would collide with fd59:7ab9::1 */
    memcpy(collide + 24, REMOTE_IP6, 16);
    assert(rewrite_ipv6_prefix(collide, sizeof(collide), 1, ETH_V6_PREFIX, VDATA_V6_PREFIX) == 0);

    /* 2. IPv6 Hop-by-Hop (0) + Fragment (44, frag_off=0) + UDP (17) checksum rewrite */
    uint8_t ext_pkt[IPV6_HDR_LEN + 8 + 8 + 12];
    memset(ext_pkt, 0, sizeof(ext_pkt));
    ext_pkt[0] = 0x60;
    ext_pkt[5] = 8 + 8 + 12;
    ext_pkt[6] = 0; /* Hop-by-Hop */
    ext_pkt[7] = 64;
    memcpy(ext_pkt + 8, TEST_CLIENT_IP6_A, 16);
    memcpy(ext_pkt + 24, REMOTE_IP6, 16);
    ext_pkt[40] = 44; /* Next: Fragment */
    ext_pkt[41] = 0;  /* 8 bytes */
    ext_pkt[48] = 17; /* Next: UDP */
    ext_pkt[50] = 0; ext_pkt[51] = 1; /* frag_off = 0, M = 1 */
    uint8_t *udp = ext_pkt + 56;
    udp[0] = 0x13; udp[1] = 0x88; /* sport 5000 */
    udp[2] = 0x00; udp[3] = 0x35; /* dport 53 */
    udp[4] = 0; udp[5] = 12;
    udp[8] = 0xDE; udp[9] = 0xAD; udp[10] = 0xBE; udp[11] = 0xEF;
    uint16_t cs0 = udp_ipv6_csum(TEST_CLIENT_IP6_A, REMOTE_IP6, udp, 12);
    udp[6] = (uint8_t)(cs0 >> 8); udp[7] = (uint8_t)(cs0 & 0xFF);

    assert(rewrite_ipv6_prefix(ext_pkt, sizeof(ext_pkt), 1, ETH_V6_PREFIX, VDATA_V6_PREFIX) == 1);
    assert(memcmp(ext_pkt + 8, TEST_VDATA_IP6_A, 16) == 0);
    uint16_t expected_cs = udp_ipv6_csum(TEST_VDATA_IP6_A, REMOTE_IP6, udp, 12);
    /* Recompute expected with csum slot zeroed */
    uint8_t saved0 = udp[6], saved1 = udp[7];
    udp[6] = 0; udp[7] = 0;
    expected_cs = udp_ipv6_csum(TEST_VDATA_IP6_A, REMOTE_IP6, udp, 12);
    assert(((uint16_t)saved0 << 8 | saved1) == expected_cs);

    /* 3. Non-initial fragment (frag_off != 0) must NOT modify payload bytes */
    uint8_t frag2[IPV6_HDR_LEN + 8 + 12];
    memset(frag2, 0, sizeof(frag2));
    frag2[0] = 0x60;
    frag2[5] = 8 + 12;
    frag2[6] = 44; /* Fragment */
    memcpy(frag2 + 8, TEST_CLIENT_IP6_A, 16);
    memcpy(frag2 + 24, REMOTE_IP6, 16);
    frag2[40] = 17; /* UDP */
    frag2[42] = 0x00; frag2[43] = 0x80; /* frag_off = 128 bytes */
    memset(frag2 + 48, 0x5A, 12);
    assert(rewrite_ipv6_prefix(frag2, sizeof(frag2), 1, ETH_V6_PREFIX, VDATA_V6_PREFIX) == 1);
    assert(memcmp(frag2 + 8, TEST_VDATA_IP6_A, 16) == 0);
    for (int i = 0; i < 12; i++) assert(frag2[48 + i] == 0x5A);

    /* 4. RX ICMPv6 Packet Too Big (type=2) rewrites BOTH outer dst & inner src + outer checksum */
    uint8_t ptb[IPV6_HDR_LEN + 8 + IPV6_HDR_LEN + 8];
    memset(ptb, 0, sizeof(ptb));
    ptb[0] = 0x60;
    ptb[5] = 8 + IPV6_HDR_LEN + 8;
    ptb[6] = 58; /* ICMPv6 */
    ptb[7] = 64;
    memcpy(ptb + 8, REMOTE_IP6, 16);
    memcpy(ptb + 24, TEST_VDATA_IP6_B, 16);
    uint8_t *icmp = ptb + IPV6_HDR_LEN;
    icmp[0] = 2; /* Packet Too Big */
    icmp[1] = 0;
    icmp[6] = 0x05; icmp[7] = 0x00; /* MTU 1280 */
    uint8_t *inner = icmp + 8;
    inner[0] = 0x60;
    inner[5] = 8;
    inner[6] = 17;
    memcpy(inner + 8, TEST_VDATA_IP6_B, 16);
    memcpy(inner + 24, REMOTE_IP6, 16);
    uint8_t *quoted_udp = inner + IPV6_HDR_LEN;
    quoted_udp[5] = 8;
    uint16_t udp_cs = udp_ipv6_csum(TEST_VDATA_IP6_B, REMOTE_IP6, quoted_udp, 8);
    quoted_udp[6] = udp_cs >> 8;
    quoted_udp[7] = udp_cs;
    uint16_t ics = icmpv6_csum(REMOTE_IP6, TEST_VDATA_IP6_B, icmp, 8 + IPV6_HDR_LEN + 8);
    icmp[2] = (uint8_t)(ics >> 8);
    icmp[3] = (uint8_t)(ics & 0xFF);

    assert(rewrite_ipv6_prefix(ptb, sizeof(ptb), 0, VDATA_V6_PREFIX, ETH_V6_PREFIX) == 1);
    assert(memcmp(ptb + 24, TEST_CLIENT_IP6_B, 16) == 0);
    assert(memcmp(inner + 8, TEST_CLIENT_IP6_B, 16) == 0);
    assert(icmpv6_csum(REMOTE_IP6, TEST_CLIENT_IP6_B, icmp, 8 + IPV6_HDR_LEN + 8) == 0);
    uint16_t translated_cs = ((uint16_t)quoted_udp[6] << 8) | quoted_udp[7];
    quoted_udp[6] = quoted_udp[7] = 0;
    assert(translated_cs == udp_ipv6_csum(TEST_CLIENT_IP6_B, REMOTE_IP6, quoted_udp, 8));
}

static void set_ipv4_checksum(uint8_t *ip) {
    ip[10] = ip[11] = 0;
    uint16_t cs = inet_csum(ip, (ip[0] & 15u) * 4u);
    ip[10] = cs >> 8;
    ip[11] = cs;
}

static void test_packet_validation(void) {
    uint8_t ip6[48] = {0x60, 0, 0, 0, 0, 8, 60};
    memcpy(ip6 + 8, ETH_V6_PREFIX, 8);
    ip6[41] = 1;
    assert(!rewrite_ipv6_prefix(ip6, sizeof(ip6), 1, ETH_V6_PREFIX, VDATA_V6_PREFIX));
    assert(!memcmp(ip6 + 8, ETH_V6_PREFIX, 8));
    uint8_t ip[56] = {0x45, 0, 0, 56, 0, 0, 0, 0, 64, 1};
    uint8_t *icmp = ip + 20, *inner = icmp + 8;
    memcpy(ip + 16, PEER_IP, 4);
    inner[0] = 0x45;
    inner[3] = 240; /* only a prefix of the reported datagram was quoted */
    inner[9] = 17;
    memcpy(inner + 12, PEER_IP, 4);
    inner[26] = 0x12;
    inner[27] = 0x34;
    set_ipv4_checksum(inner);
    icmp[0] = 3;
    icmp[1] = 4;
    uint16_t sum = inet_csum(icmp, 36);
    icmp[2] = sum >> 8;
    icmp[3] = sum;
    set_ipv4_checksum(ip);
    assert(!ipv4_length(ip, sizeof(ip) - 1));
    assert(ipv4_length(ip, sizeof(ip)) == sizeof(ip));
    assert(rewrite_ipv4_addr(ip, sizeof(ip), 0, PEER_IP, ETH_CLIENT_IP));
    assert(!memcmp(inner + 12, ETH_CLIENT_IP, 4));
    assert(inet_csum(ip, 20) == 0 && inet_csum(inner, 20) == 0 && inet_csum(icmp, 36) == 0);
}

static void test_ra_withdrawal_and_write_accounting(void) {
    int tap[2];
    assert(socketpair(AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK, 0, tap) == 0);
    struct eth_session s = {.eth_fd = tap[0], .cfd = -1, .mtu = 1400};
    s.ra_tfd = timerfd_create(CLOCK_BOOTTIME, TFD_NONBLOCK);
    assert(s.ra_tfd >= 0);
    pthread_mutex_init(&s.eth_write_mtx, NULL);
    pthread_mutex_init(&s.ra_mtx, NULL);
    set_ipv6_active(&s, 1);
    set_ipv6_active(&s, 0);
    /* A timer or RS callback queued before withdrawal finally gets the lock. */
    eth_refresh_ra(&s, ALL_NODES_MAC, ALL_NODES_IP6);
    uint8_t packet[256];
    assert(read(tap[1], packet, sizeof(packet)) > 0);
    assert(read(tap[1], packet, sizeof(packet)) > 0);
    assert(packet[ETH_HDR_LEN + IPV6_HDR_LEN + 6] == 0 && packet[ETH_HDR_LEN + IPV6_HDR_LEN + 7] == 0);
    assert(read(tap[1], packet, sizeof(packet)) < 0 && errno == EAGAIN);
    assert(s.tap_packets == 2 && s.tap_bytes > 0 && s.write_drops == 0);
    close(tap[0]);
    s.eth_fd = -1;
    eth_write_frame(&s, packet, sizeof(packet));
    assert(s.tap_packets == 2 && s.write_drops == 1);
    close(tap[1]);
    close(s.ra_tfd);
    pthread_mutex_destroy(&s.ra_mtx);
    pthread_mutex_destroy(&s.eth_write_mtx);
}

static void *run_eth_session(void *arg) {
    struct eth_test_ctx *ctx = arg;
    serve_eth_session_fd(ctx->cfd, ctx->eth_fd, TEST_CLIENT_MAC, ctx->request, ctx->helper);
    return NULL;
}

static void test_peer_identity(void) {
    uint8_t id[REQUEST_ID_LEN];
    int random = open("/dev/urandom", O_RDONLY);
    assert(random >= 0 && read_full(random, id, sizeof(id)) == 0);
    close(random);
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    char *name = addr.sun_path + 1;
    memcpy(name, SOCKET_PREFIX, sizeof(SOCKET_PREFIX) - 1);
    static const char hex[] = "0123456789abcdef";
    for (size_t i = 0; i < REQUEST_ID_LEN; ++i) {
        name[sizeof(SOCKET_PREFIX) - 1 + i * 2] = hex[id[i] >> 4];
        name[sizeof(SOCKET_PREFIX) + i * 2] = hex[id[i] & 15];
    }
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + sizeof(SOCKET_PREFIX) + 2 * REQUEST_ID_LEN;
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    assert(server >= 0 && bind(server, (struct sockaddr *)&addr, len) == 0 && listen(server, 4) == 0);
    assert(connect_app(id, getuid() + 1) == -1);
    int peer = accept(server, NULL, NULL);
    assert(peer >= 0);
    close(peer);
    int ok = connect_app(id, getuid());
    assert(ok >= 0);
    peer = accept(server, NULL, NULL);
    assert(peer >= 0);
    close(peer);
    close(ok);
    close(server);
}

static void test_eth_session(int p2p_route_ok) {
    int ctrl[2], eth[2], tun[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, ctrl) == 0);
    assert(socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, eth) == 0);
    assert(socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, tun) == 0);
    g_tun_fd = tun[0];

    struct eth_test_ctx ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.cfd = ctrl[1];
    ctx.eth_fd = eth[0];
    ctx.helper = "/proc/self/exe";
    memcpy(ctx.request, "ETH2", 4);
    /* Request MTU 1200 (< 1280 IPv6 minimum) to verify clamping to 1400 */
    ctx.request[4] = (uint8_t)(1200 >> 8);
    ctx.request[5] = (uint8_t)(1200 & 0xFF);
    memcpy(ctx.request + 8, DEFAULT_DNS1, 4);
    memcpy(ctx.request + 12, DEFAULT_DNS2, 4);

    pthread_t thread;
    assert(pthread_create(&thread, NULL, run_eth_session, &ctx) == 0);

    uint8_t ready = 0;
    assert(read_full(ctrl[0], &ready, 1) == 0 && ready == 1);

    /* 1. ARP request for ETH_GW_IP -> ARP reply with ETH_GW_MAC */
    uint8_t arp[42];
    memset(arp, 0, sizeof(arp));
    memset(arp, 0xFF, 6);
    memcpy(arp + 6, TEST_CLIENT_MAC, 6);
    arp[12] = 0x08; arp[13] = 0x06;
    arp[14] = 0x00; arp[15] = 0x01;
    arp[16] = 0x08; arp[17] = 0x00;
    arp[18] = 6; arp[19] = 4;
    arp[20] = 0x00; arp[21] = 0x01;
    memcpy(arp + 22, TEST_CLIENT_MAC, 6);
    memcpy(arp + 28, ETH_CLIENT_IP, 4);
    memcpy(arp + 38, ETH_GW_IP, 4);
    assert(write(eth[1], arp, sizeof(arp)) == (ssize_t)sizeof(arp));

    uint8_t rep[1024];
    ssize_t n = read(eth[1], rep, sizeof(rep));
    assert(n == 42 && rep[20] == 0x00 && rep[21] == 0x02);
    assert(memcmp(rep + 22, ETH_GW_MAC, 6) == 0 && memcmp(rep + 28, ETH_GW_IP, 4) == 0);

    /* 2. DHCP DISCOVER -> DHCP OFFER with 10.250.1.2 */
    uint8_t dhcp[ETH_HDR_LEN + 20 + 8 + 244];
    memset(dhcp, 0, sizeof(dhcp));
    memset(dhcp, 0xFF, 6);
    memcpy(dhcp + 6, TEST_CLIENT_MAC, 6);
    dhcp[12] = 0x08; dhcp[13] = 0x00;
    uint8_t *dip = dhcp + ETH_HDR_LEN;
    dip[0] = 0x45; dip[9] = 17;
    uint8_t *du = dip + 20;
    du[0] = 0; du[1] = 68; du[2] = 0; du[3] = 67;
    dip[2] = 1; dip[3] = 16;
    du[5] = 252;
    uint8_t *dd = du + 8;
    dd[0] = 1; dd[1] = 1; dd[2] = 6;
    memcpy(dd + 28, TEST_CLIENT_MAC, 6);
    memcpy(dd + 236, "\x63\x82\x53\x63", 4);
    dd[240] = 53; dd[241] = 1; dd[242] = 1; dd[243] = 255;
    set_ipv4_checksum(dip);
    assert(write(eth[1], dhcp, sizeof(dhcp)) == (ssize_t)sizeof(dhcp));

    n = read(eth[1], rep, sizeof(rep));
    assert(n >= ETH_HDR_LEN + 20 + 8 + 244);
    assert(memcmp(rep + ETH_HDR_LEN + 20 + 8 + 16, ETH_CLIENT_IP, 4) == 0);

    /* 3. BT fallback TX & RX IPv4 rewrite (10.250.1.2 <-> 192.168.199.1) */
    uint8_t eth_pkt[ETH_HDR_LEN + 20];
    memset(eth_pkt, 0, sizeof(eth_pkt));
    memcpy(eth_pkt, ETH_GW_MAC, 6);
    memcpy(eth_pkt + 6, TEST_CLIENT_MAC, 6);
    eth_pkt[12] = 0x08; eth_pkt[13] = 0x00;
    eth_pkt[ETH_HDR_LEN] = 0x45;
    eth_pkt[ETH_HDR_LEN + 3] = 20;
    memcpy(eth_pkt + ETH_HDR_LEN + 12, ETH_CLIENT_IP, 4);
    memcpy(eth_pkt + ETH_HDR_LEN + 16, REMOTE_IP, 4);
    set_ipv4_checksum(eth_pkt + ETH_HDR_LEN);
    assert(write(eth[1], eth_pkt, sizeof(eth_pkt)) == (ssize_t)sizeof(eth_pkt));

    uint8_t chdr[3], cpay[64];
    assert(read_full(ctrl[0], chdr, 3) == 0 && chdr[0] == ETH_MSG_BT_PKT);
    uint16_t clen = (uint16_t)((chdr[1] << 8) | chdr[2]);
    assert(clen == 20 && read_full(ctrl[0], cpay, clen) == 0);
    assert(memcmp(cpay + 12, BT_TAP_IP, 4) == 0);

    uint8_t bt_rx[23] = {ETH_MSG_BT_PKT, 0, 20, 0x45, 0, 0, 20};
    memcpy(bt_rx + 3 + 12, REMOTE_IP, 4);
    memcpy(bt_rx + 3 + 16, BT_TAP_IP, 4);
    set_ipv4_checksum(bt_rx + 3);
    assert(write_full(ctrl[0], bt_rx, sizeof(bt_rx)) == 0);
    n = read(eth[1], rep, sizeof(rep));
    assert(n == ETH_HDR_LEN + 20 && memcmp(rep + ETH_HDR_LEN + 16, ETH_CLIENT_IP, 4) == 0);

    /* 4. Switch to 5G P2P dual-stack (80-byte payload with IPv6 link-local gateway) */
    uint8_t p2p_cmd[83];
    memset(p2p_cmd, 0, sizeof(p2p_cmd));
    p2p_cmd[0] = ETH_MSG_SET_P2P;
    p2p_cmd[1] = 0; p2p_cmd[2] = 80;
    strcpy((char *)(p2p_cmd + 3), p2p_route_ok ? "192.168.49.100" : "192.168.49.101");
    strcpy((char *)(p2p_cmd + 19), "p2p-wlan0-0");
    strcpy((char *)(p2p_cmd + 35), "fe80::ecd3:b2ff:fe22:ee9e");
    assert(write_full(ctrl[0], p2p_cmd, sizeof(p2p_cmd)) == 0);
    assert(read_full(ctrl[0], chdr, 3) == 0 && chdr[0] == ETH_MSG_SET_P2P);
    assert(((chdr[1] << 8) | chdr[2]) == 1 && read_full(ctrl[0], cpay, 1) == 0);
    assert(cpay[0] == (p2p_route_ok ? 1 : 0));

    if (p2p_route_ok) {
        /* 4b. Unsolicited IPv6 Router Advertisement emitted on eth9 with clamped MTU 1400 */
        n = read(eth[1], rep, sizeof(rep));
        assert(n >= ETH_HDR_LEN + IPV6_HDR_LEN + 32);
        assert(rep[12] == 0x86 && rep[13] == 0xDD && rep[ETH_HDR_LEN + IPV6_HDR_LEN] == 134);
        /* Option 5 (MTU) starts at RA + 16 + 8 = RA + 24; value at RA + 28..31 */
        const uint8_t *ra = rep + ETH_HDR_LEN + IPV6_HDR_LEN;
        assert(ra[24] == 5 && ((ra[30] << 8) | ra[31]) == 1400);

        /* Disable IPv6 on this session, keeping the same IPv4 gateway. */
        p2p_cmd[2] = 32;
        assert(write_full(ctrl[0], p2p_cmd, 3 + 32) == 0);
        assert(read_full(ctrl[0], chdr, 3) == 0 && chdr[0] == ETH_MSG_SET_P2P);
        assert(chdr[1] == 0 && chdr[2] == 1 && read_full(ctrl[0], cpay, 1) == 0 && cpay[0] == 1);
        n = read(eth[1], rep, sizeof(rep));
        assert(n >= ETH_HDR_LEN + IPV6_HDR_LEN + 16 && ra[0] == 134 && ra[6] == 0 && ra[7] == 0);

        /* 5. P2P TX & RX IPv4 rewrite (10.250.1.2 <-> 10.250.0.2 via vdata0) */
        assert(write(eth[1], eth_pkt, sizeof(eth_pkt)) == (ssize_t)sizeof(eth_pkt));
        uint8_t tun_pkt[20];
        assert(read(tun[1], tun_pkt, sizeof(tun_pkt)) == sizeof(tun_pkt));
        assert(memcmp(tun_pkt + 12, PEER_IP, 4) == 0);

        memcpy(tun_pkt + 12, REMOTE_IP, 4);
        memcpy(tun_pkt + 16, PEER_IP, 4);
        set_ipv4_checksum(tun_pkt);
        assert(write(tun[1], tun_pkt, sizeof(tun_pkt)) == sizeof(tun_pkt));
        n = read(eth[1], rep, sizeof(rep));
        assert(n == ETH_HDR_LEN + 20 && memcmp(rep + ETH_HDR_LEN + 16, ETH_CLIENT_IP, 4) == 0);

        /* Re-enable on the same socket. A usable upstream restores the default route. */
        p2p_cmd[2] = 80;
        assert(write_full(ctrl[0], p2p_cmd, sizeof(p2p_cmd)) == 0);
        assert(read_full(ctrl[0], chdr, 3) == 0 && chdr[0] == ETH_MSG_SET_P2P);
        assert(chdr[1] == 0 && chdr[2] == 1 && read_full(ctrl[0], cpay, 1) == 0 && cpay[0] == 1);
        n = read(eth[1], rep, sizeof(rep));
        assert(n >= ETH_HDR_LEN + IPV6_HDR_LEN + 16 && ra[0] == 134 && ((ra[6] << 8) | ra[7]) == RA_ROUTER_LIFETIME);

        /* 6. RFC 4861 NDP validation: invalid Hop Limit (64) ignored, valid NS -> NA */
        uint8_t ns[ETH_HDR_LEN + IPV6_HDR_LEN + 24];
        memset(ns, 0, sizeof(ns));
        memcpy(ns, ETH_GW_MAC, 6);
        memcpy(ns + 6, TEST_CLIENT_MAC, 6);
        ns[12] = 0x86; ns[13] = 0xDD;
        ns[ETH_HDR_LEN] = 0x60;
        ns[ETH_HDR_LEN + 5] = 24;
        ns[ETH_HDR_LEN + 6] = 58;
        ns[ETH_HDR_LEN + 7] = 64; /* Invalid Hop Limit */
        memcpy(ns + ETH_HDR_LEN + 8, TEST_CLIENT_IP6_A, 16);
        memcpy(ns + ETH_HDR_LEN + 24, ETH_GW_LL, 16);
        ns[ETH_HDR_LEN + IPV6_HDR_LEN] = 135;
        memcpy(ns + ETH_HDR_LEN + IPV6_HDR_LEN + 8, ETH_GW_LL, 16);
        uint16_t nscs = icmpv6_csum(TEST_CLIENT_IP6_A, ETH_GW_LL, ns + ETH_HDR_LEN + IPV6_HDR_LEN, 24);
        ns[ETH_HDR_LEN + IPV6_HDR_LEN + 2] = (uint8_t)(nscs >> 8);
        ns[ETH_HDR_LEN + IPV6_HDR_LEN + 3] = (uint8_t)(nscs & 0xFF);
        assert(write(eth[1], ns, sizeof(ns)) == (ssize_t)sizeof(ns));

        /* Now send valid NS with Hop Limit == 255 -> must receive NA */
        ns[ETH_HDR_LEN + 7] = 255;
        assert(write(eth[1], ns, sizeof(ns)) == (ssize_t)sizeof(ns));
        n = read(eth[1], rep, sizeof(rep));
        assert(n == ETH_HDR_LEN + IPV6_HDR_LEN + 32 && rep[ETH_HDR_LEN + IPV6_HDR_LEN] == 136);

        /* 7. Multi-address IPv6 stateless prefix rewrite: send A then B, receive B then A */
        uint8_t eth_pkt6[ETH_HDR_LEN + IPV6_HDR_LEN + 8];
        memset(eth_pkt6, 0, sizeof(eth_pkt6));
        memcpy(eth_pkt6, ETH_GW_MAC, 6);
        memcpy(eth_pkt6 + 6, TEST_CLIENT_MAC, 6);
        eth_pkt6[12] = 0x86; eth_pkt6[13] = 0xDD;
        eth_pkt6[ETH_HDR_LEN] = 0x60;
        eth_pkt6[ETH_HDR_LEN + 5] = 8;
        eth_pkt6[ETH_HDR_LEN + 6] = 17;
        eth_pkt6[ETH_HDR_LEN + 7] = 64;
        memcpy(eth_pkt6 + ETH_HDR_LEN + 8, TEST_CLIENT_IP6_A, 16);
        memcpy(eth_pkt6 + ETH_HDR_LEN + 24, REMOTE_IP6, 16);
        eth_pkt6[ETH_HDR_LEN + IPV6_HDR_LEN + 5] = 8;
        eth_pkt6[ETH_HDR_LEN + IPV6_HDR_LEN + 6] = 0x12;
        eth_pkt6[ETH_HDR_LEN + IPV6_HDR_LEN + 7] = 0x34;
        assert(write(eth[1], eth_pkt6, sizeof(eth_pkt6)) == (ssize_t)sizeof(eth_pkt6));

        memcpy(eth_pkt6 + ETH_HDR_LEN + 8, TEST_CLIENT_IP6_B, 16);
        assert(write(eth[1], eth_pkt6, sizeof(eth_pkt6)) == (ssize_t)sizeof(eth_pkt6));

        uint8_t tun_pkt6_a[IPV6_HDR_LEN + 8], tun_pkt6_b[IPV6_HDR_LEN + 8];
        assert(read(tun[1], tun_pkt6_a, sizeof(tun_pkt6_a)) == sizeof(tun_pkt6_a));
        assert(memcmp(tun_pkt6_a + 8, TEST_VDATA_IP6_A, 16) == 0);
        assert(read(tun[1], tun_pkt6_b, sizeof(tun_pkt6_b)) == sizeof(tun_pkt6_b));
        assert(memcmp(tun_pkt6_b + 8, TEST_VDATA_IP6_B, 16) == 0);

        /* Reply to B first, then A: both must map back to their distinct client IPv6 addresses */
        memcpy(tun_pkt6_b + 8, REMOTE_IP6, 16);
        memcpy(tun_pkt6_b + 24, TEST_VDATA_IP6_B, 16);
        assert(write(tun[1], tun_pkt6_b, sizeof(tun_pkt6_b)) == sizeof(tun_pkt6_b));
        n = read(eth[1], rep, sizeof(rep));
        assert(n == ETH_HDR_LEN + IPV6_HDR_LEN + 8);
        assert(memcmp(rep + ETH_HDR_LEN + 24, TEST_CLIENT_IP6_B, 16) == 0);

        memcpy(tun_pkt6_a + 8, REMOTE_IP6, 16);
        memcpy(tun_pkt6_a + 24, TEST_VDATA_IP6_A, 16);
        assert(write(tun[1], tun_pkt6_a, sizeof(tun_pkt6_a)) == sizeof(tun_pkt6_a));
        n = read(eth[1], rep, sizeof(rep));
        assert(n == ETH_HDR_LEN + IPV6_HDR_LEN + 8);
        assert(memcmp(rep + ETH_HDR_LEN + 24, TEST_CLIENT_IP6_A, 16) == 0);

        /* 8. Invalid/failed SET_P2P while IPv6 was active must withdraw old RA (router_lifetime=0) */
        uint8_t bad_p2p[35];
        memset(bad_p2p, 0, sizeof(bad_p2p));
        bad_p2p[0] = ETH_MSG_SET_P2P;
        bad_p2p[1] = 0; bad_p2p[2] = 32;
        strcpy((char *)(bad_p2p + 3), "8.8.8.8"); /* rejected public IP */
        strcpy((char *)(bad_p2p + 19), "p2p-wlan0-0");
        assert(write_full(ctrl[0], bad_p2p, sizeof(bad_p2p)) == 0);
        assert(read_full(ctrl[0], chdr, 3) == 0 && chdr[0] == ETH_MSG_SET_P2P);
        assert(((chdr[1] << 8) | chdr[2]) == 1 && read_full(ctrl[0], cpay, 1) == 0 && cpay[0] == 0);

        n = read(eth[1], rep, sizeof(rep));
        assert(n >= ETH_HDR_LEN + IPV6_HDR_LEN + 16);
        assert(rep[12] == 0x86 && rep[13] == 0xDD && rep[ETH_HDR_LEN + IPV6_HDR_LEN] == 134);
        assert(rep[ETH_HDR_LEN + IPV6_HDR_LEN + 6] == 0 && rep[ETH_HDR_LEN + IPV6_HDR_LEN + 7] == 0);
    }

    shutdown(ctrl[0], SHUT_RDWR);
    close(ctrl[0]);
    assert(pthread_join(thread, NULL) == 0);
    close(eth[0]);
    close(eth[1]);
    close(tun[0]);
    close(tun[1]);
}

/* Device-only check. Run with the display off and USB disconnected, then
 * wake the tablet. BOOTTIME - MONOTONIC proves that suspend really occurred. */
static int test_suspend_ra(void) {
    int eth[2], tun[2], ctrl[2];
    assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, eth) == 0);
    struct timeval read_timeout = {.tv_sec = 15};
    assert(setsockopt(eth[1], SOL_SOCKET, SO_RCVTIMEO, &read_timeout, sizeof(read_timeout)) == 0);
    assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, tun) == 0);
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, ctrl) == 0);
    g_tun_fd = tun[0];
    g_client_stop_efd = eventfd(0, EFD_NONBLOCK);
    struct eth_session s = {.eth_fd = eth[0], .cfd = ctrl[0], .mtu = DEFAULT_MTU};
    s.ra_tfd = timerfd_create(CLOCK_BOOTTIME, TFD_NONBLOCK);
    assert(s.ra_tfd >= 0 && g_client_stop_efd >= 0);
    pthread_mutex_init(&s.eth_write_mtx, NULL);
    pthread_mutex_init(&s.ra_mtx, NULL);
    set_ipv6_active(&s, 1);
    uint8_t packet[256];
    assert(read(eth[1], packet, sizeof(packet)) > 0); /* discard initial RA */
    /* Shorten only the test interval. The normal event loop sends each RA. */
    struct itimerspec timer = {.it_value = {.tv_sec = 5}, .it_interval = {.tv_sec = 5}};
    assert(timerfd_settime(s.ra_tfd, 0, &timer, NULL) == 0);
    pthread_t worker;
    assert(pthread_create(&worker, NULL, eth_dataplane_thread, &s) == 0);
    struct timespec m0, m;
    clock_gettime(CLOCK_MONOTONIC, &m0);
    int64_t start = elapsed_ms();
    puts("Waiting for suspend and a refreshed RA"); fflush(stdout);
    int result = 1;
    while (elapsed_ms() - start < 300000) {
        ssize_t n = read(eth[1], packet, sizeof(packet));
        clock_gettime(CLOCK_MONOTONIC, &m);
        int64_t awake = (m.tv_sec - m0.tv_sec) * 1000 + (m.tv_nsec - m0.tv_nsec) / 1000000;
        int64_t slept = elapsed_ms() - start - awake;
        assert(n >= ETH_HDR_LEN + IPV6_HDR_LEN + 16);
        uint8_t *ip = packet + ETH_HDR_LEN, *ra = ip + IPV6_HDR_LEN;
        assert(ra[0] == 134 && ((ra[6] << 8) | ra[7]) == RA_ROUTER_LIFETIME);
        assert(icmpv6_csum(ip + 8, ip + 24, ra, n - ETH_HDR_LEN - IPV6_HDR_LEN) == 0);
        if (slept >= 5000) {
            /* Discard queued frames and require a fresh RA after resume. */
            while (recv(eth[1], packet, sizeof(packet), MSG_DONTWAIT) > 0) {}
            n = read(eth[1], packet, sizeof(packet));
            assert(n >= ETH_HDR_LEN + IPV6_HDR_LEN + 16 && ra[0] == 134);
            assert(((ra[6] << 8) | ra[7]) == RA_ROUTER_LIFETIME);
            assert(icmpv6_csum(ip + 8, ip + 24, ra, n - ETH_HDR_LEN - IPV6_HDR_LEN) == 0);
            printf("PASS RA after suspend (%" PRId64 " ms suspended)\n", slept);
            result = 0;
            break;
        }
    }
    write_efd(g_client_stop_efd);
    pthread_join(worker, NULL);
    if (result) puts("No confirmed suspend during test window");
    return result;
}

int main(int argc, char **argv) {
    if (argc >= 2) {
        if (strcmp(argv[1], "--suspend-ra") == 0) return test_suspend_ra();
        if (strcmp(argv[1], "clear") == 0) return 0;
        if (strcmp(argv[1], "stall") == 0) { sleep(30); return 1; }
        if (strcmp(argv[1], "apply-status") == 0 && (argc == 4 || argc == 5) &&
                strcmp(argv[2], "192.168.49.100") == 0) return argc == 5 ? ROUTE_DUAL_STACK : 0;
        return 1;
    }
    alarm(12);
    assert(run_route_helper("/proc/self/exe", "stall", NULL, NULL, NULL) < 0);
    test_packet_validation();
    test_ra_withdrawal_and_write_accounting();
    test_ipv6_ext_headers_and_icmpv6_err();
    test_peer_identity();
    g_client_stop_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    assert(g_client_stop_efd >= 0);
    test_eth_session(0);
    test_eth_session(1);
    close(g_client_stop_efd);
    puts("PASS Unix peer UID, ETH2 ARP/DHCP, BT & P2P IPv4/IPv6 multi-addr/ext-hdr/PMTUD/NDP/RA-withdraw");
    return 0;
}

/* Regression test for native Ethernet (ETH2) handshake, ARP, DHCP, BT & P2P IPv4/IPv6 forwarding. */
#define _GNU_SOURCE
#define main bridge_main
#include "../native/tabs9_p2p_bridge.c"
#undef main
#include <assert.h>

static const uint8_t TEST_CLIENT_MAC[6] = {0x02, 0x11, 0x22, 0x33, 0x44, 0x55};
static const uint8_t REMOTE_IP[4] = {223, 5, 5, 5};
static const uint8_t TEST_CLIENT_IP6[16] = {
    0xfd, 0x59, 0x7a, 0xb9, 0x00, 0x01, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x42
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
    strcpy(name, SOCKET_PREFIX);
    for (size_t i = 0; i < sizeof(id); i++) {
        sprintf(name + strlen(SOCKET_PREFIX) + i * 2, "%02x", id[i]);
    }
    int listener = socket(AF_UNIX, SOCK_STREAM, 0);
    assert(listener >= 0);
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name);
    assert(bind(listener, (void *)&addr, len) == 0 && listen(listener, 4) == 0);
    int authorized = connect_app(id, getuid());
    assert(authorized >= 0);
    close(authorized);
    assert(connect_app(id, getuid() + 1) < 0);
    close(listener);
}

static void test_eth_session(int p2p_route_ok) {
    int ctrl[2], eth[2], tun[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, ctrl) == 0);
    assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, eth) == 0);
    assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, tun) == 0);
    g_tun_fd = tun[0];
#ifdef __ANDROID__
    const char *helper = p2p_route_ok ? "/system/bin/true" : "/system/bin/false";
#else
    const char *helper = p2p_route_ok ? "/bin/true" : "/bin/false";
#endif

    struct eth_test_ctx ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.cfd = ctrl[1];
    ctx.eth_fd = eth[0];
    ctx.helper = helper;
    memcpy(ctx.request, ETH_MAGIC, 4);
    ctx.request[4] = (1400 >> 8) & 0xFF;
    ctx.request[5] = 1400 & 0xFF;
    memcpy(ctx.request + 8, DEFAULT_DNS1, 4);
    memcpy(ctx.request + 12, DEFAULT_DNS2, 4);
    memcpy(ctx.request + 16, DEFAULT_DNS6, 16);

    pthread_t thread;
    assert(pthread_create(&thread, NULL, run_eth_session, &ctx) == 0);

    uint8_t ack = 0;
    assert(read_full(ctrl[0], &ack, 1) == 0 && ack == 1);

    /* 1. ARP request for 10.250.1.1 -> ARP reply */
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
    assert(write(eth[1], arp, sizeof(arp)) == sizeof(arp));

    uint8_t rep[600];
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
    uint8_t *dd = du + 8;
    dd[0] = 1; dd[1] = 1; dd[2] = 6;
    memcpy(dd + 28, TEST_CLIENT_MAC, 6);
    memcpy(dd + 236, "\x63\x82\x53\x63", 4);
    dd[240] = 53; dd[241] = 1; dd[242] = 1; dd[243] = 255;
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
    assert(write(eth[1], eth_pkt, sizeof(eth_pkt)) == (ssize_t)sizeof(eth_pkt));

    uint8_t chdr[3], cpay[64];
    assert(read_full(ctrl[0], chdr, 3) == 0 && chdr[0] == ETH_MSG_BT_PKT);
    uint16_t clen = (uint16_t)((chdr[1] << 8) | chdr[2]);
    assert(clen == 20 && read_full(ctrl[0], cpay, clen) == 0);
    assert(memcmp(cpay + 12, BT_TAP_IP, 4) == 0);

    /* BT RX reply back to eth9 */
    uint8_t bt_rx[23] = {ETH_MSG_BT_PKT, 0, 20, 0x45, 0, 0, 20};
    memcpy(bt_rx + 3 + 12, REMOTE_IP, 4);
    memcpy(bt_rx + 3 + 16, BT_TAP_IP, 4);
    assert(write_full(ctrl[0], bt_rx, sizeof(bt_rx)) == 0);
    n = read(eth[1], rep, sizeof(rep));
    assert(n == ETH_HDR_LEN + 20 && memcmp(rep + ETH_HDR_LEN + 16, ETH_CLIENT_IP, 4) == 0);

    /* 4. Switch to 5G P2P dual-stack (80-byte payload with IPv6 link-local gateway) */
    uint8_t p2p_cmd[83];
    memset(p2p_cmd, 0, sizeof(p2p_cmd));
    p2p_cmd[0] = ETH_MSG_SET_P2P;
    p2p_cmd[1] = 0; p2p_cmd[2] = 80;
    strcpy((char *)(p2p_cmd + 3), "192.168.49.100");
    strcpy((char *)(p2p_cmd + 19), "p2p-wlan0-0");
    strcpy((char *)(p2p_cmd + 35), "fe80::ecd3:b2ff:fe22:ee9e");
    assert(write_full(ctrl[0], p2p_cmd, sizeof(p2p_cmd)) == 0);
    assert(read_full(ctrl[0], chdr, 3) == 0 && chdr[0] == ETH_MSG_SET_P2P);
    assert(((chdr[1] << 8) | chdr[2]) == 1 && read_full(ctrl[0], cpay, 1) == 0);
    assert(cpay[0] == (p2p_route_ok ? 1 : 0));

    if (p2p_route_ok) {
        /* 4b. Unsolicited IPv6 Router Advertisement emitted on eth9 when IPv6 activates */
        n = read(eth[1], rep, sizeof(rep));
        assert(n >= ETH_HDR_LEN + IPV6_HDR_LEN + 16);
        assert(rep[12] == 0x86 && rep[13] == 0xDD && rep[ETH_HDR_LEN + IPV6_HDR_LEN] == 134);

        /* 5. P2P TX & RX IPv4 rewrite (10.250.1.2 <-> 10.250.0.2 via vdata0) */
        assert(write(eth[1], eth_pkt, sizeof(eth_pkt)) == (ssize_t)sizeof(eth_pkt));
        uint8_t tun_pkt[20];
        assert(read(tun[1], tun_pkt, sizeof(tun_pkt)) == sizeof(tun_pkt));
        assert(memcmp(tun_pkt + 12, PEER_IP, 4) == 0);

        memcpy(tun_pkt + 12, REMOTE_IP, 4);
        memcpy(tun_pkt + 16, PEER_IP, 4);
        assert(write(tun[1], tun_pkt, sizeof(tun_pkt)) == sizeof(tun_pkt));
        n = read(eth[1], rep, sizeof(rep));
        assert(n == ETH_HDR_LEN + 20 && memcmp(rep + ETH_HDR_LEN + 16, ETH_CLIENT_IP, 4) == 0);

        /* 6. NDP Neighbor Solicitation for ETH_GW_LL -> Neighbor Advertisement */
        uint8_t ns[ETH_HDR_LEN + IPV6_HDR_LEN + 24];
        memset(ns, 0, sizeof(ns));
        memcpy(ns, ETH_GW_MAC, 6);
        memcpy(ns + 6, TEST_CLIENT_MAC, 6);
        ns[12] = 0x86; ns[13] = 0xDD;
        ns[ETH_HDR_LEN] = 0x60;
        ns[ETH_HDR_LEN + 5] = 24;
        ns[ETH_HDR_LEN + 6] = 58;
        ns[ETH_HDR_LEN + 7] = 255;
        memcpy(ns + ETH_HDR_LEN + 8, TEST_CLIENT_IP6, 16);
        memcpy(ns + ETH_HDR_LEN + 24, ETH_GW_LL, 16);
        ns[ETH_HDR_LEN + IPV6_HDR_LEN] = 135;
        memcpy(ns + ETH_HDR_LEN + IPV6_HDR_LEN + 8, ETH_GW_LL, 16);
        assert(write(eth[1], ns, sizeof(ns)) == (ssize_t)sizeof(ns));
        n = read(eth[1], rep, sizeof(rep));
        assert(n == ETH_HDR_LEN + IPV6_HDR_LEN + 32 && rep[ETH_HDR_LEN + IPV6_HDR_LEN] == 136);

        /* 7. P2P TX & RX IPv6 rewrite (fd59:7ab9:1::42 <-> fd59:7ab9::2 via vdata0) */
        uint8_t eth_pkt6[ETH_HDR_LEN + IPV6_HDR_LEN + 8];
        memset(eth_pkt6, 0, sizeof(eth_pkt6));
        memcpy(eth_pkt6, ETH_GW_MAC, 6);
        memcpy(eth_pkt6 + 6, TEST_CLIENT_MAC, 6);
        eth_pkt6[12] = 0x86; eth_pkt6[13] = 0xDD;
        eth_pkt6[ETH_HDR_LEN] = 0x60;
        eth_pkt6[ETH_HDR_LEN + 5] = 8;
        eth_pkt6[ETH_HDR_LEN + 6] = 17;
        eth_pkt6[ETH_HDR_LEN + 7] = 64;
        memcpy(eth_pkt6 + ETH_HDR_LEN + 8, TEST_CLIENT_IP6, 16);
        memcpy(eth_pkt6 + ETH_HDR_LEN + 24, REMOTE_IP6, 16);
        eth_pkt6[ETH_HDR_LEN + IPV6_HDR_LEN + 5] = 8;
        eth_pkt6[ETH_HDR_LEN + IPV6_HDR_LEN + 6] = 0x12;
        eth_pkt6[ETH_HDR_LEN + IPV6_HDR_LEN + 7] = 0x34;
        assert(write(eth[1], eth_pkt6, sizeof(eth_pkt6)) == (ssize_t)sizeof(eth_pkt6));

        uint8_t tun_pkt6[IPV6_HDR_LEN + 8];
        assert(read(tun[1], tun_pkt6, sizeof(tun_pkt6)) == sizeof(tun_pkt6));
        assert(memcmp(tun_pkt6 + 8, VDATA_PEER_IP6, 16) == 0);

        memcpy(tun_pkt6 + 8, REMOTE_IP6, 16);
        memcpy(tun_pkt6 + 24, VDATA_PEER_IP6, 16);
        assert(write(tun[1], tun_pkt6, sizeof(tun_pkt6)) == sizeof(tun_pkt6));
        n = read(eth[1], rep, sizeof(rep));
        assert(n == ETH_HDR_LEN + IPV6_HDR_LEN + 8);
        assert(memcmp(rep + ETH_HDR_LEN + 24, TEST_CLIENT_IP6, 16) == 0);
    }

    shutdown(ctrl[0], SHUT_RDWR);
    close(ctrl[0]);
    assert(pthread_join(thread, NULL) == 0);
    close(eth[0]);
    close(eth[1]);
    close(tun[0]);
    close(tun[1]);
}

int main(void) {
    alarm(12);
    test_peer_identity();
    g_client_stop_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    assert(g_client_stop_efd >= 0);
    test_eth_session(0);
    test_eth_session(1);
    close(g_client_stop_efd);
    puts("PASS Unix peer UID, ETH2 ARP/DHCP, BT & P2P IPv4/IPv6 NDP & rewrite, and route refusal");
    return 0;
}

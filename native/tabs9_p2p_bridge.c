#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/if.h>
#include <linux/if_tun.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define MAX_PKT 4096
#define ETH_HDR_LEN 14
#define BRIDGE_PORT 19949
#define APP_DIR "/data/user/0/local.tabs9.opluscompat"
#define SOCKET_PREFIX "tabs9.vdata."
#define REQUEST_ID_LEN 16

#define ETH_DEV_NAME "eth9"
#define ETH_MAGIC "ETH2"
#define ETH_MSG_BT_PKT 0x01
#define ETH_MSG_SET_P2P 0x02
#define ETH_MSG_CLEAR_P2P 0x03
#define ETH_MSG_STATS 0x04

static const uint8_t BT_TAP_IP[4] = {192, 168, 199, 1};
static const uint8_t PEER_IP[4] = {10, 250, 0, 2};
static const uint8_t ETH_GW_MAC[6] = {0x02, 0x7a, 0xb5, 0x09, 0x01, 0x01};
static const uint8_t ETH_GW_IP[4] = {10, 250, 1, 1};
static const uint8_t ETH_CLIENT_IP[4] = {10, 250, 1, 2};
static const uint8_t ETH_MASK_IP[4] = {255, 255, 255, 252};
static const uint8_t DEFAULT_DNS1[4] = {223, 5, 5, 5};
static const uint8_t DEFAULT_DNS2[4] = {223, 6, 6, 6};

static int g_tun_fd = -1;
static int g_term_efd = -1;
static int g_client_stop_efd = -1;
static volatile sig_atomic_t g_terminate = 0;

static void write_efd(int efd) {
    if (efd >= 0) {
        uint64_t one = 1;
        ssize_t w = write(efd, &one, sizeof(one));
        (void)w;
    }
}

static void drain_efd(int efd) {
    if (efd >= 0) {
        uint64_t val = 0;
        while (read(efd, &val, sizeof(val)) > 0) {
            /* drained */
        }
    }
}

static void handle_term_signal(int sig) {
    (void)sig;
    g_terminate = 1;
    write_efd(g_client_stop_efd);
    write_efd(g_term_efd);
}

static uint16_t inet_csum(const uint8_t *buf, size_t len) {
    uint32_t sum = 0;
    for (size_t i = 0; i + 1 < len; i += 2) {
        sum += ((uint32_t)buf[i] << 8) | buf[i + 1];
    }
    if (len & 1) sum += (uint32_t)buf[len - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    return (uint16_t)(~sum);
}

static uint16_t udp_ipv4_csum(const uint8_t src[4], const uint8_t dst[4],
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

static void csum_replace4(uint8_t *csum_ptr, const uint8_t old_ip[4],
                          const uint8_t new_ip[4], int is_udp) {
    uint32_t old_sum = ((uint32_t)csum_ptr[0] << 8) | csum_ptr[1];
    if (is_udp && old_sum == 0) return;
    uint32_t sum = (~old_sum) & 0xFFFFu;
    for (int i = 0; i < 4; i += 2) {
        uint32_t old_w = ((uint32_t)old_ip[i] << 8) | old_ip[i + 1];
        uint32_t new_w = ((uint32_t)new_ip[i] << 8) | new_ip[i + 1];
        sum += ((~old_w) & 0xFFFFu) + new_w;
    }
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    uint16_t res = (uint16_t)(~sum);
    if (is_udp && res == 0) res = 0xFFFFu;
    csum_ptr[0] = (uint8_t)(res >> 8);
    csum_ptr[1] = (uint8_t)(res & 0xFF);
}

static void rewrite_ipv4_addr(uint8_t *pkt, size_t len, int is_src,
                              const uint8_t old_ip[4], const uint8_t new_ip[4]) {
    if (len < 20 || (pkt[0] >> 4) != 4) return;
    size_t ihl = (size_t)(pkt[0] & 0x0F) * 4;
    if (ihl < 20 || len < ihl) return;
    size_t ip_off = is_src ? 12 : 16;
    if (memcmp(pkt + ip_off, old_ip, 4) != 0) return;

    memcpy(pkt + ip_off, new_ip, 4);
    csum_replace4(pkt + 10, old_ip, new_ip, 0);

    uint16_t frag_off = (uint16_t)(((pkt[6] & 0x1F) << 8) | pkt[7]);
    if (frag_off != 0) return;

    uint8_t proto = pkt[9];
    if (proto == 6 && len >= ihl + 20) {
        csum_replace4(pkt + ihl + 16, old_ip, new_ip, 0);
    } else if (proto == 17 && len >= ihl + 8) {
        csum_replace4(pkt + ihl + 6, old_ip, new_ip, 1);
    }
}

static int read_full(int fd, uint8_t *buf, size_t n) {
    size_t got = 0;
    while (got < n) {
        ssize_t r = read(fd, buf + got, n - got);
        if (r < 0) {
            if (errno == EINTR) {
                if (g_terminate) return -1;
                continue;
            }
            return -1;
        }
        if (r == 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

static int write_full(int fd, const uint8_t *buf, size_t n) {
    size_t sent = 0;
    while (sent < n) {
        ssize_t w = write(fd, buf + sent, n - sent);
        if (w < 0) {
            if (errno == EINTR) {
                if (g_terminate) return -1;
                continue;
            }
            return -1;
        }
        if (w == 0) return -1;
        sent += (size_t)w;
    }
    return 0;
}

static int open_tun_dev(const char *dev_name, short flags) {
    int fd = open("/dev/tun", O_RDWR | O_CLOEXEC);
    if (fd < 0) fd = open("/dev/net/tun", O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        perror("open /dev/tun");
        return -1;
    }
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    ifr.ifr_flags = flags | IFF_NO_PI;
    strncpy(ifr.ifr_name, dev_name, IFNAMSIZ - 1);
    if (ioctl(fd, TUNSETIFF, &ifr) < 0) {
        perror("ioctl TUNSETIFF");
        close(fd);
        return -1;
    }
    return fd;
}

static int configure_tap_up(int tap_fd, const char *dev_name, int mtu, uint8_t mac_out[6]) {
    int carrier = 1;
    (void)ioctl(tap_fd, TUNSETCARRIER, &carrier);

    int ctl = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (ctl < 0) return -1;

    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, dev_name, IFNAMSIZ - 1);
    if (ioctl(ctl, SIOCGIFHWADDR, &ifr) == 0) {
        memcpy(mac_out, ifr.ifr_hwaddr.sa_data, 6);
    } else {
        memset(mac_out, 0xFF, 6);
    }

    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, dev_name, IFNAMSIZ - 1);
    ifr.ifr_mtu = mtu;
    if (ioctl(ctl, SIOCSIFMTU, &ifr) < 0) {
        close(ctl);
        return -1;
    }

    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, dev_name, IFNAMSIZ - 1);
    if (ioctl(ctl, SIOCGIFFLAGS, &ifr) < 0) {
        close(ctl);
        return -1;
    }
    ifr.ifr_flags |= IFF_UP | IFF_RUNNING;
    if (ioctl(ctl, SIOCSIFFLAGS, &ifr) < 0) {
        close(ctl);
        return -1;
    }
    close(ctl);
    return 0;
}

static int is_valid_p2p_gateway(const char *gw) {
    struct in_addr in;
    if (inet_pton(AF_INET, gw, &in) != 1) return 0;
    uint32_t h = ntohl(in.s_addr);
    uint8_t o0 = (uint8_t)((h >> 24) & 0xFF);
    uint8_t o1 = (uint8_t)((h >> 16) & 0xFF);
    uint8_t o2 = (uint8_t)((h >> 8) & 0xFF);
    uint8_t o3 = (uint8_t)(h & 0xFF);
    if (o0 == 192 && o1 == 168 && o2 == 199) return 0;
    if (o0 == 10 && o1 == 250 && (o2 == 0 || o2 == 1) && o3 < 4) return 0;
    return (o0 == 10)
            || (o0 == 172 && o1 >= 16 && o1 <= 31)
            || (o0 == 192 && o1 == 168);
}

static int is_valid_p2p_iface(const char *iface) {
    size_t len = strlen(iface);
    if (len < 5 || len >= IFNAMSIZ) return 0;
    if (strncmp(iface, "p2p-", 4) != 0) return 0;
    for (size_t i = 0; i < len; i++) {
        char c = iface[i];
        int ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
        if (!ok) return 0;
    }
    return 1;
}

static int is_nonzero_ip4(const uint8_t ip[4]) {
    return (ip[0] | ip[1] | ip[2] | ip[3]) != 0;
}

/* UDP carries a rendezvous ID only. All control and traffic use a credential-checked
 * Unix socket. Dial from the daemon so the app does not need connectto access to su. */
static int connect_app(const uint8_t id[REQUEST_ID_LEN], uid_t app_uid) {
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    char *name = addr.sun_path + 1;
    memcpy(name, SOCKET_PREFIX, sizeof(SOCKET_PREFIX) - 1);
    static const char hex[] = "0123456789abcdef";
    for (size_t i = 0; i < REQUEST_ID_LEN; ++i) {
        name[sizeof(SOCKET_PREFIX) - 1 + i * 2] = hex[id[i] >> 4];
        name[sizeof(SOCKET_PREFIX) + i * 2] = hex[id[i] & 15];
    }
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + sizeof(SOCKET_PREFIX) + 2 * REQUEST_ID_LEN;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -1;
    struct ucred peer = {0};
    socklen_t size = sizeof(peer);
    if (connect(fd, (struct sockaddr *)&addr, len) < 0 ||
        getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) < 0 || peer.uid != app_uid ||
        fcntl(fd, F_SETFL, 0) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static int run_route_helper(const char *route_script, const char *action,
                            const char *gw, const char *iface) {
    if (!route_script || !route_script[0]) return 0;
    pid_t pid = fork();
    if (pid < 0) return -1;
    if (pid == 0) {
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            if (devnull > STDERR_FILENO) close(devnull);
        }
        if (gw && iface) {
            char *const argv[] = {(char *)route_script, (char *)action,
                                  (char *)gw, (char *)iface, NULL};
            execv(route_script, argv);
        } else {
            char *const argv[] = {(char *)route_script, (char *)action, NULL};
            execv(route_script, argv);
        }
        _exit(127);
    }
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return -1;
    }
    return (WIFEXITED(status) && WEXITSTATUS(status) == 0) ? 0 : -1;
}

struct eth_session {
    int cfd;
    int eth_fd;
    int mtu;
    uint8_t dns1[4];
    uint8_t dns2[4];
    uint8_t client_mac[6];
    int p2p_active;
    int stopping;
    pthread_mutex_t cfd_write_mtx;
    pthread_mutex_t eth_write_mtx;
    uint64_t rx_bytes;
    uint64_t tx_bytes;
};

static int eth_send_ctrl(struct eth_session *s, uint8_t type, const uint8_t *payload, uint16_t len) {
    uint8_t hdr[3];
    hdr[0] = type;
    hdr[1] = (uint8_t)(len >> 8);
    hdr[2] = (uint8_t)(len & 0xFF);
    pthread_mutex_lock(&s->cfd_write_mtx);
    int rc = write_full(s->cfd, hdr, sizeof(hdr));
    if (rc == 0 && len > 0) {
        rc = write_full(s->cfd, payload, len);
    }
    pthread_mutex_unlock(&s->cfd_write_mtx);
    return rc;
}

static void eth_write_frame(struct eth_session *s, const uint8_t *frame, size_t len) {
    pthread_mutex_lock(&s->eth_write_mtx);
    ssize_t w = write(s->eth_fd, frame, len);
    (void)w;
    pthread_mutex_unlock(&s->eth_write_mtx);
}

static void eth_handle_arp(struct eth_session *s, const uint8_t *pkt, size_t len) {
    if (len < 42) return;
    if (pkt[14] != 0x00 || pkt[15] != 0x01 || pkt[16] != 0x08 || pkt[17] != 0x00) return;
    if (pkt[18] != 6 || pkt[19] != 4 || pkt[20] != 0x00 || pkt[21] != 0x01) return;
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

static int eth_try_handle_dhcp(struct eth_session *s, const uint8_t *pkt, size_t len, size_t ihl) {
    if (len < ETH_HDR_LEN + ihl + 8 + 240) return 0;
    const uint8_t *udp = pkt + ETH_HDR_LEN + ihl;
    uint16_t sport = (uint16_t)((udp[0] << 8) | udp[1]);
    uint16_t dport = (uint16_t)((udp[2] << 8) | udp[3]);
    if (sport != 68 || dport != 67) return 0;

    const uint8_t *dhcp = udp + 8;
    size_t dhcp_len = len - (ETH_HDR_LEN + ihl + 8);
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
    if (is_nonzero_ip4(s->dns2) && memcmp(s->dns1, s->dns2, 4) != 0) {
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

static void eth_try_handle_gw_icmp(struct eth_session *s, const uint8_t *pkt, size_t len, size_t ihl) {
    if (len < ETH_HDR_LEN + ihl + 8 || len > ETH_HDR_LEN + MAX_PKT) return;
    if (pkt[ETH_HDR_LEN + ihl] != 8) return;
    uint8_t rep[ETH_HDR_LEN + MAX_PKT];
    memcpy(rep, pkt, len);
    memcpy(rep, pkt + 6, 6);
    memcpy(rep + 6, ETH_GW_MAC, 6);
    uint8_t *ip = rep + ETH_HDR_LEN;
    memcpy(ip + 12, ETH_GW_IP, 4);
    memcpy(ip + 16, pkt + ETH_HDR_LEN + 12, 4);
    ip[10] = 0; ip[11] = 0;
    uint16_t ics = inet_csum(ip, ihl);
    ip[10] = (uint8_t)(ics >> 8); ip[11] = (uint8_t)(ics & 0xFF);
    uint8_t *icmp = ip + ihl;
    size_t icmp_len = len - ETH_HDR_LEN - ihl;
    icmp[0] = 0;
    icmp[2] = 0; icmp[3] = 0;
    uint16_t ccs = inet_csum(icmp, icmp_len);
    icmp[2] = (uint8_t)(ccs >> 8); icmp[3] = (uint8_t)(ccs & 0xFF);
    eth_write_frame(s, rep, len);
}

static int is_local_or_multicast_dst(const uint8_t dst[4]) {
    if (dst[0] >= 224) return 1;
    if (dst[0] == 10 && dst[1] == 250 && dst[2] == 1 && dst[3] <= 3) return 1;
    return 0;
}

static void *eth_dataplane_thread(void *arg) {
    struct eth_session *s = (struct eth_session *)arg;
    uint8_t buf[ETH_HDR_LEN + MAX_PKT];
    struct pollfd pfds[3];
    pfds[0].fd = s->eth_fd;
    pfds[0].events = POLLIN;
    pfds[1].fd = g_tun_fd;
    pfds[1].events = POLLIN;
    pfds[2].fd = g_client_stop_efd;
    pfds[2].events = POLLIN;

    while (!__atomic_load_n(&s->stopping, __ATOMIC_ACQUIRE) && !g_terminate) {
        int rc = poll(pfds, 3, -1);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pfds[2].revents & POLLIN) break;

        if (pfds[0].revents & POLLIN) {
            ssize_t n = read(s->eth_fd, buf, sizeof(buf));
            if (n < 0) {
                if (errno != EINTR) break;
            } else if (n >= ETH_HDR_LEN) {
                uint16_t et = (uint16_t)((buf[12] << 8) | buf[13]);
                if (et == 0x0806) {
                    eth_handle_arp(s, buf, (size_t)n);
                } else if (et == 0x0800 && n >= ETH_HDR_LEN + 20) {
                    uint8_t *ip = buf + ETH_HDR_LEN;
                    size_t ip_len = (size_t)n - ETH_HDR_LEN;
                    size_t ihl = (size_t)(ip[0] & 0x0F) * 4;
                    if ((ip[0] >> 4) == 4 && ihl >= 20 && ip_len >= ihl) {
                        if (ip[9] == 17 && eth_try_handle_dhcp(s, buf, (size_t)n, ihl)) {
                            /* Handled locally by built-in DHCP responder */
                        } else if (memcmp(ip + 16, ETH_GW_IP, 4) == 0) {
                            if (ip[9] == 1) eth_try_handle_gw_icmp(s, buf, (size_t)n, ihl);
                        } else if (!is_local_or_multicast_dst(ip + 16)
                                && memcmp(ip + 12, ETH_CLIENT_IP, 4) == 0) {
                            __atomic_fetch_add(&s->tx_bytes, (uint64_t)ip_len, __ATOMIC_RELAXED);
                            if (__atomic_load_n(&s->p2p_active, __ATOMIC_ACQUIRE)) {
                                rewrite_ipv4_addr(ip, ip_len, 1, ETH_CLIENT_IP, PEER_IP);
                                ssize_t w = write(g_tun_fd, ip, ip_len);
                                (void)w;
                            } else {
                                rewrite_ipv4_addr(ip, ip_len, 1, ETH_CLIENT_IP, BT_TAP_IP);
                                if (eth_send_ctrl(s, ETH_MSG_BT_PKT, ip, (uint16_t)ip_len) < 0) {
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }

        if (pfds[1].revents & POLLIN) {
            ssize_t r = read(g_tun_fd, buf + ETH_HDR_LEN, MAX_PKT);
            if (r < 0) {
                if (errno != EINTR) break;
            } else if (r >= 20 && __atomic_load_n(&s->p2p_active, __ATOMIC_ACQUIRE)
                    && (buf[ETH_HDR_LEN] >> 4) == 4) {
                __atomic_fetch_add(&s->rx_bytes, (uint64_t)r, __ATOMIC_RELAXED);
                rewrite_ipv4_addr(buf + ETH_HDR_LEN, (size_t)r, 0, PEER_IP, ETH_CLIENT_IP);
                memcpy(buf, s->client_mac, 6);
                memcpy(buf + 6, ETH_GW_MAC, 6);
                buf[12] = 0x08; buf[13] = 0x00;
                eth_write_frame(s, buf, ETH_HDR_LEN + (size_t)r);
            }
        }
    }
    shutdown(s->cfd, SHUT_RDWR);
    return NULL;
}

static void serve_eth_session_fd(int cfd, int eth_fd, const uint8_t client_mac[6],
                                 const uint8_t request[32], const char *route_script) {
    struct eth_session s;
    memset(&s, 0, sizeof(s));
    s.cfd = cfd;
    s.eth_fd = eth_fd;
    s.mtu = ((int)request[4] << 8) | request[5];
    if (s.mtu < 1200 || s.mtu > 1500) s.mtu = 1400;
    memcpy(s.dns1, is_nonzero_ip4(request + 8) ? (request + 8) : DEFAULT_DNS1, 4);
    memcpy(s.dns2, is_nonzero_ip4(request + 12) ? (request + 12) : DEFAULT_DNS2, 4);
    memcpy(s.client_mac, client_mac, 6);
    pthread_mutex_init(&s.cfd_write_mtx, NULL);
    pthread_mutex_init(&s.eth_write_mtx, NULL);

    const uint8_t ready = 1;
    if (write_full(cfd, &ready, 1) < 0) {
        pthread_mutex_destroy(&s.cfd_write_mtx);
        pthread_mutex_destroy(&s.eth_write_mtx);
        close(cfd);
        return;
    }

    struct timeval tv = {.tv_sec = 0, .tv_usec = 0};
    setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    drain_efd(g_client_stop_efd);
    pthread_t dp_tid;
    if (pthread_create(&dp_tid, NULL, eth_dataplane_thread, &s) != 0) {
        pthread_mutex_destroy(&s.cfd_write_mtx);
        pthread_mutex_destroy(&s.eth_write_mtx);
        close(cfd);
        return;
    }

    uint8_t hdr[3];
    uint8_t frame[ETH_HDR_LEN + MAX_PKT];
    while (!g_terminate && read_full(cfd, hdr, sizeof(hdr)) == 0) {
        uint8_t type = hdr[0];
        uint16_t len = (uint16_t)(((uint16_t)hdr[1] << 8) | hdr[2]);
        if (len > MAX_PKT) break;
        if (len > 0 && read_full(cfd, frame + ETH_HDR_LEN, len) < 0) break;

        if (type == ETH_MSG_BT_PKT) {
            if (len >= 20 && !__atomic_load_n(&s.p2p_active, __ATOMIC_ACQUIRE)
                    && (frame[ETH_HDR_LEN] >> 4) == 4) {
                __atomic_fetch_add(&s.rx_bytes, (uint64_t)len, __ATOMIC_RELAXED);
                rewrite_ipv4_addr(frame + ETH_HDR_LEN, len, 0, BT_TAP_IP, ETH_CLIENT_IP);
                memcpy(frame, s.client_mac, 6);
                memcpy(frame + 6, ETH_GW_MAC, 6);
                frame[12] = 0x08; frame[13] = 0x00;
                eth_write_frame(&s, frame, ETH_HDR_LEN + len);
            }
        } else if (type == ETH_MSG_SET_P2P) {
            uint8_t ok = 0;
            if (len == 32 && memchr(frame + ETH_HDR_LEN, 0, 16)
                    && memchr(frame + ETH_HDR_LEN + 16, 0, 16)) {
                char gw[16], iface[IFNAMSIZ];
                memcpy(gw, frame + ETH_HDR_LEN, 16);
                memcpy(iface, frame + ETH_HDR_LEN + 16, 16);
                if (is_valid_p2p_gateway(gw) && is_valid_p2p_iface(iface)) {
                    __atomic_store_n(&s.p2p_active, 0, __ATOMIC_RELEASE);
                    if (run_route_helper(route_script, "apply", gw, iface) == 0) {
                        __atomic_store_n(&s.p2p_active, 1, __ATOMIC_RELEASE);
                        ok = 1;
                    }
                }
            }
            if (eth_send_ctrl(&s, ETH_MSG_SET_P2P, &ok, 1) < 0) break;
        } else if (type == ETH_MSG_CLEAR_P2P) {
            __atomic_store_n(&s.p2p_active, 0, __ATOMIC_RELEASE);
            run_route_helper(route_script, "clear", NULL, NULL);
            uint8_t st = 0;
            if (eth_send_ctrl(&s, ETH_MSG_SET_P2P, &st, 1) < 0) break;
        } else if (type == ETH_MSG_STATS) {
            uint64_t rx = __atomic_load_n(&s.rx_bytes, __ATOMIC_RELAXED);
            uint64_t tx = __atomic_load_n(&s.tx_bytes, __ATOMIC_RELAXED);
            uint8_t stats[16];
            for (int i = 0; i < 8; i++) {
                stats[i] = (uint8_t)(rx >> (56 - i * 8));
                stats[8 + i] = (uint8_t)(tx >> (56 - i * 8));
            }
            if (eth_send_ctrl(&s, ETH_MSG_STATS, stats, sizeof(stats)) < 0) break;
        }
    }

    __atomic_store_n(&s.stopping, 1, __ATOMIC_RELEASE);
    __atomic_store_n(&s.p2p_active, 0, __ATOMIC_RELEASE);
    write_efd(g_client_stop_efd);
    shutdown(cfd, SHUT_RDWR);
    pthread_join(dp_tid, NULL);
    drain_efd(g_client_stop_efd);
    close(cfd);
    pthread_mutex_destroy(&s.cfd_write_mtx);
    pthread_mutex_destroy(&s.eth_write_mtx);
    run_route_helper(route_script, "clear", NULL, NULL);
}

static void serve_client(int cfd, const char *route_script) {
    int buf_sz = 262144;
    setsockopt(cfd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
    setsockopt(cfd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));

    struct timeval tv = {.tv_sec = 2, .tv_usec = 0};
    setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    uint8_t request[32];
    if (read_full(cfd, request, sizeof(request)) < 0 || memcmp(request, ETH_MAGIC, 4) != 0) {
        close(cfd);
        return;
    }

    int mtu = ((int)request[4] << 8) | request[5];
    if (mtu < 1200 || mtu > 1500) mtu = 1400;
    uint8_t client_mac[6];
    int eth_fd = open_tun_dev(ETH_DEV_NAME, IFF_TAP);
    if (eth_fd < 0 || configure_tap_up(eth_fd, ETH_DEV_NAME, mtu, client_mac) < 0) {
        if (eth_fd >= 0) close(eth_fd);
        close(cfd);
        return;
    }

    serve_eth_session_fd(cfd, eth_fd, client_mac, request, route_script);
    close(eth_fd);
}

int main(int argc, char **argv) {
    if (argc != 2) return 1;
    const char *route_script = argv[1];
    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_term_signal;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    int lock = open("/dev/.tabs9_p2p_bridge.lock", O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (lock < 0 || flock(lock, LOCK_EX) < 0) return 1;

    g_term_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    g_client_stop_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (g_term_efd < 0 || g_client_stop_efd < 0) {
        perror("eventfd");
        return 1;
    }

    g_tun_fd = open_tun_dev("vdata0", IFF_TUN);
    if (g_tun_fd < 0) return 1;

    if (run_route_helper(route_script, "init", NULL, NULL) < 0) return 1;

    int lfd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (lfd < 0) {
        perror("socket");
        return 1;
    }

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(BRIDGE_PORT);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        perror("bind");
        return 1;
    }

    uint8_t drain[MAX_PKT];
    while (!g_terminate) {
        struct pollfd fds[3];
        fds[0].fd = lfd;
        fds[0].events = POLLIN;
        fds[1].fd = g_tun_fd;
        fds[1].events = POLLIN;
        fds[2].fd = g_term_efd;
        fds[2].events = POLLIN;
        int rc = poll(fds, 3, -1);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (fds[2].revents & POLLIN) break;
        if (fds[1].revents & POLLIN) {
            ssize_t d = read(g_tun_fd, drain, sizeof(drain));
            (void)d;
        }
        if (fds[0].revents & POLLIN) {
            uint8_t id[REQUEST_ID_LEN + 1];
            struct sockaddr_in from = {0};
            socklen_t size = sizeof(from);
            ssize_t n = recvfrom(lfd, id, sizeof(id), 0, (struct sockaddr *)&from, &size);
            if (n == REQUEST_ID_LEN && from.sin_addr.s_addr == htonl(INADDR_LOOPBACK)) {
                struct stat app;
                if (lstat(APP_DIR, &app) < 0 || !S_ISDIR(app.st_mode) || app.st_uid < 10000) continue;
                int cfd = connect_app(id, app.st_uid);
                if (cfd >= 0) serve_client(cfd, route_script);
            }
        }
    }

    run_route_helper(route_script, "clear", NULL, NULL);
    close(lfd);
    close(g_tun_fd);
    close(g_client_stop_efd);
    close(g_term_efd);
    close(lock);
    return 0;
}

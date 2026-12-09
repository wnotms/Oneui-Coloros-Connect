#include "bridge_internal.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/if.h>
#include <linux/if_tun.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <inttypes.h>
#include <syslog.h>
#include <time.h>
#include <sys/eventfd.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/timerfd.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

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

static int set_ra_timer(int tfd, int enable) {
    struct itimerspec its;
    memset(&its, 0, sizeof(its));
    if (enable) {
        its.it_value.tv_sec = RA_REFRESH_INTERVAL_SEC;
        its.it_interval.tv_sec = RA_REFRESH_INTERVAL_SEC;
    }
    return timerfd_settime(tfd, 0, &its, NULL);
}

static void handle_term_signal(int sig) {
    (void)sig;
    g_terminate = 1;
    write_efd(g_client_stop_efd);
    write_efd(g_term_efd);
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
    int fd = open("/dev/tun", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) fd = open("/dev/net/tun", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) {
        syslog(LOG_ERR, "open /dev/tun: %s", strerror(errno));
        return -1;
    }
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    ifr.ifr_flags = flags | IFF_NO_PI;
    strncpy(ifr.ifr_name, dev_name, IFNAMSIZ - 1);
    if (ioctl(fd, TUNSETIFF, &ifr) < 0) {
        syslog(LOG_ERR, "ioctl TUNSETIFF: %s", strerror(errno));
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
    if (ioctl(ctl, SIOCGIFHWADDR, &ifr) < 0) {
        close(ctl);
        return -1;
    }
    memcpy(mac_out, ifr.ifr_hwaddr.sa_data, 6);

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

static int is_valid_p2p_gateway6(const char *gw6) {
    if (!gw6 || !gw6[0]) return 0;
    struct in6_addr in6;
    if (inet_pton(AF_INET6, gw6, &in6) != 1) return 0;
    return in6.s6_addr[0] == 0xfe && (in6.s6_addr[1] & 0xc0) == 0x80;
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

/* Only the packaged apply-status command uses exit 10 for dual stack. */
#define ROUTE_DUAL_STACK 10
#ifndef ROUTE_TIMEOUT_MS
#define ROUTE_TIMEOUT_MS 15000
#endif

static int64_t elapsed_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int run_route_helper(const char *route_script, const char *action,
                            const char *gw, const char *iface, const char *gw6) {
    if (!route_script || !route_script[0]) return -1;
    pid_t pid = fork();
    if (pid < 0) return -1;
    if (pid == 0) {
        if (setpgid(0, 0) < 0) _exit(127);
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            if (devnull > STDERR_FILENO) close(devnull);
        }
        if (gw && iface && gw6 && gw6[0]) {
            char *const argv[] = {(char *)route_script, (char *)action,
                                  (char *)gw, (char *)iface, (char *)gw6, NULL};
            execv(route_script, argv);
        } else if (gw && iface) {
            char *const argv[] = {(char *)route_script, (char *)action,
                                  (char *)gw, (char *)iface, NULL};
            execv(route_script, argv);
        } else {
            char *const argv[] = {(char *)route_script, (char *)action, NULL};
            execv(route_script, argv);
        }
        _exit(127);
    }
    /* Set the group from both sides so a timeout also stops ip/iptables
     * descendants that might otherwise modify routes after rollback. */
    (void)setpgid(pid, pid);
    int status;
    int64_t deadline = elapsed_ms() + ROUTE_TIMEOUT_MS;
    int pidfd = -1;
#ifdef SYS_pidfd_open
    pidfd = (int)syscall(SYS_pidfd_open, pid, 0);
#endif
    if (pidfd >= 0) {
        struct pollfd pfd = {.fd = pidfd, .events = POLLIN};
        for (;;) {
            int64_t left = deadline - elapsed_ms();
            if (left <= 0) {
                close(pidfd);
                goto route_timeout;
            }
            int prc = poll(&pfd, 1, (int)(left > 60000 ? 60000 : left));
            if (prc < 0 && errno == EINTR) continue;
            if (prc > 0) break;
            if (prc == 0) {
                close(pidfd);
                goto route_timeout;
            }
            break;
        }
        close(pidfd);
        while (waitpid(pid, &status, 0) < 0) {
            if (errno != EINTR) return -1;
        }
    } else {
        long sleep_ns = 1000000L; /* 1ms -> 2ms -> 4ms -> 8ms -> 16ms fallback */
        for (;;) {
            pid_t done = waitpid(pid, &status, WNOHANG);
            if (done == pid) break;
            if (done < 0 && errno != EINTR) return -1;
            if (elapsed_ms() >= deadline) goto route_timeout;
            struct timespec pause = {.tv_nsec = sleep_ns};
            nanosleep(&pause, NULL);
            if (sleep_ns < 16000000L) sleep_ns <<= 1;
        }
    }
    if (WIFEXITED(status)) {
        int rc = WEXITSTATUS(status);
        if (rc == 0 || (rc == ROUTE_DUAL_STACK && strcmp(action, "apply-status") == 0)) return rc;
    }
    syslog(LOG_WARNING, "route %s failed (wait status %d)", action, status);
    return -1;
route_timeout:
    kill(-pid, SIGKILL);
    kill(pid, SIGKILL);
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    syslog(LOG_ERR, "route %s timed out", action);
    return -1;
}

static int eth_send_ctrl(struct eth_session *s, uint8_t type, const uint8_t *payload, uint16_t len) {
    uint8_t hdr[3] = {type, (uint8_t)(len >> 8), (uint8_t)(len & 0xFF)};
    pthread_mutex_lock(&s->cfd_write_mtx);
    int rc = 0;
    if (len == 0) {
        rc = write_full(s->cfd, hdr, sizeof(hdr));
    } else {
        struct iovec iov[2] = {
            {.iov_base = hdr, .iov_len = sizeof(hdr)},
            {.iov_base = (void *)payload, .iov_len = len}
        };
        size_t total = sizeof(hdr) + len;
        size_t sent = 0;
        while (sent < total) {
            struct iovec cur[2];
            int cnt;
            if (sent < sizeof(hdr)) {
                cur[0].iov_base = hdr + sent;
                cur[0].iov_len = sizeof(hdr) - sent;
                cur[1] = iov[1];
                cnt = 2;
            } else {
                cur[0].iov_base = (uint8_t *)payload + (sent - sizeof(hdr));
                cur[0].iov_len = total - sent;
                cnt = 1;
            }
            ssize_t w = writev(s->cfd, cur, cnt);
            if (w < 0) {
                if (errno == EINTR && !g_terminate) continue;
                rc = -1;
                break;
            }
            if (w == 0) { rc = -1; break; }
            sent += (size_t)w;
        }
    }
    pthread_mutex_unlock(&s->cfd_write_mtx);
    return rc;
}

/* TUN/TAP writes are datagrams. Retrying a short write as a stream would
 * inject the tail as a second packet. Count congestion without blocking RA. */
static void write_packet(struct eth_session *s, int fd, const uint8_t *packet, size_t len,
                         uint64_t *packets, uint64_t *bytes) {
    ssize_t n;
    do {
        n = write(fd, packet, len);
    } while (n < 0 && errno == EINTR && !g_terminate);
    if (n == (ssize_t)len) {
        __atomic_fetch_add(packets, 1, __ATOMIC_RELAXED);
        __atomic_fetch_add(bytes, len, __ATOMIC_RELAXED);
        return;
    }
    int error = n < 0 ? errno : EIO;
    uint64_t drops = __atomic_add_fetch(&s->write_drops, 1, __ATOMIC_RELAXED);
    if ((drops & (drops - 1)) == 0)
        syslog(LOG_WARNING, "%s write failed: %s (drops=%" PRIu64 ")",
               fd == g_tun_fd ? "TUN" : "TAP", strerror(error), drops);
    if (error == EBADF || error == ENODEV || error == EIO) shutdown(s->cfd, SHUT_RDWR);
}

void eth_write_frame(struct eth_session *s, const uint8_t *frame, size_t len) {
    pthread_mutex_lock(&s->eth_write_mtx);
    write_packet(s, s->eth_fd, frame, len, &s->tap_packets, &s->tap_bytes);
    pthread_mutex_unlock(&s->eth_write_mtx);
}

void eth_refresh_ra(struct eth_session *s, const uint8_t dst_mac[6], const uint8_t dst_ip6[16]) {
    pthread_mutex_lock(&s->ra_mtx);
    if (__atomic_load_n(&s->p2p_v6_active, __ATOMIC_ACQUIRE))
        eth_send_ra(s, dst_mac, dst_ip6, RA_ROUTER_LIFETIME);
    pthread_mutex_unlock(&s->ra_mtx);
}

static void set_ipv6_active(struct eth_session *s, int enabled) {
    pthread_mutex_lock(&s->ra_mtx);
    if (set_ra_timer(s->ra_tfd, enabled) < 0 && enabled) {
        syslog(LOG_ERR, "IPv6 RA timer unavailable: %s", strerror(errno));
        enabled = 0;
    }
    int old = __atomic_exchange_n(&s->p2p_v6_active, enabled, __ATOMIC_ACQ_REL);
    if (enabled || old)
        eth_send_ra(s, ALL_NODES_MAC, ALL_NODES_IP6, enabled ? RA_ROUTER_LIFETIME : 0);
    pthread_mutex_unlock(&s->ra_mtx);
}

static void *eth_dataplane_thread(void *arg) {
    struct eth_session *s = (struct eth_session *)arg;
    uint8_t buf[ETH_HDR_LEN + MAX_PKT];
    struct pollfd pfds[4];
    pfds[0].fd = s->eth_fd;
    pfds[0].events = POLLIN;
    pfds[1].fd = g_tun_fd;
    pfds[1].events = POLLIN;
    pfds[2].fd = g_client_stop_efd;
    pfds[2].events = POLLIN;
    pfds[3].fd = s->ra_tfd;
    pfds[3].events = POLLIN;
    nfds_t nfds = (s->ra_tfd >= 0) ? 4 : 3;

    while (!__atomic_load_n(&s->stopping, __ATOMIC_ACQUIRE) && !g_terminate) {
        int rc = poll(pfds, nfds, -1);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pfds[2].revents & POLLIN) break;
        if ((pfds[0].revents | pfds[1].revents) & (POLLHUP | POLLERR | POLLNVAL)) break;

        if (nfds == 4 && (pfds[3].revents & POLLIN)) {
            uint64_t ticks = 0;
            ssize_t tr = read(s->ra_tfd, &ticks, sizeof(ticks));
            if (tr == sizeof(ticks)) eth_refresh_ra(s, ALL_NODES_MAC, ALL_NODES_IP6);
        }

        if (pfds[0].revents & POLLIN) {
            ssize_t n = read(s->eth_fd, buf, sizeof(buf));
            if (n < 0) {
                if (errno != EINTR && errno != EAGAIN) break;
            } else if (n >= ETH_HDR_LEN) {
                uint16_t et = (uint16_t)((buf[12] << 8) | buf[13]);
                if (et == 0x0806) {
                    eth_handle_arp(s, buf, (size_t)n);
                } else if (et == 0x0800 && n >= ETH_HDR_LEN + 20) {
                    uint8_t *ip = buf + ETH_HDR_LEN;
                    size_t ip_len = ipv4_length(ip, (size_t)n - ETH_HDR_LEN);
                    size_t ihl = (size_t)(ip[0] & 0x0F) * 4;
                    if (ip_len) {
                        int whole = !(ip[6] & 0x3f) && !ip[7];
                        if (whole && ip[9] == 17 && eth_try_handle_dhcp(s, buf, ETH_HDR_LEN + ip_len, ihl)) {
                            /* Handled locally by built-in DHCP responder */
                        } else if (memcmp(ip + 16, ETH_GW_IP, 4) == 0) {
                            if (whole && ip[9] == 1) eth_try_handle_gw_icmp(s, buf, ETH_HDR_LEN + ip_len, ihl);
                        } else if (!is_local_or_multicast_dst(ip + 16)
                                && memcmp(ip + 12, ETH_CLIENT_IP, 4) == 0) {
                            if (__atomic_load_n(&s->p2p_active, __ATOMIC_ACQUIRE)) {
                                if (rewrite_ipv4_addr(ip, ip_len, 1, ETH_CLIENT_IP, PEER_IP))
                                    write_packet(s, g_tun_fd, ip, ip_len, &s->tun_packets, &s->tun_bytes);
                            } else {
                                if (!rewrite_ipv4_addr(ip, ip_len, 1, ETH_CLIENT_IP, BT_TAP_IP)) continue;
                                if (eth_send_ctrl(s, ETH_MSG_BT_PKT, ip, (uint16_t)ip_len) < 0) {
                                    break;
                                }
                                s->bt_packets++;
                                s->bt_bytes += ip_len;
                            }
                        }
                    }
                } else if (et == 0x86DD && n >= ETH_HDR_LEN + IPV6_HDR_LEN) {
                    uint8_t *ip6 = buf + ETH_HDR_LEN;
                    size_t ip6_len = ipv6_length(ip6, (size_t)n - ETH_HDR_LEN);
                    if (ip6_len) {
                        if (eth_try_handle_ndp(s, buf, (size_t)n)) {
                            /* Handled locally by built-in NDP responder */
                        } else if (__atomic_load_n(&s->p2p_v6_active, __ATOMIC_ACQUIRE)
                                && !is_local_or_multicast_dst6(ip6 + 24)
                                && rewrite_ipv6_prefix(ip6, ip6_len, 1, ETH_V6_PREFIX, VDATA_V6_PREFIX)) {
                            write_packet(s, g_tun_fd, ip6, ip6_len, &s->tun_packets, &s->tun_bytes);
                        }
                    }
                }
            }
        }

        if (pfds[1].revents & POLLIN) {
            ssize_t r = read(g_tun_fd, buf + ETH_HDR_LEN, MAX_PKT);
            if (r < 0) {
                if (errno != EINTR && errno != EAGAIN) break;
            } else if (r >= 20 && __atomic_load_n(&s->p2p_active, __ATOMIC_ACQUIRE)
                    && (buf[ETH_HDR_LEN] >> 4) == 4) {
                size_t total = ipv4_length(buf + ETH_HDR_LEN, (size_t)r);
                if (!total || !rewrite_ipv4_addr(buf + ETH_HDR_LEN, total, 0, PEER_IP, ETH_CLIENT_IP)) continue;
                memcpy(buf, s->client_mac, 6);
                memcpy(buf + 6, ETH_GW_MAC, 6);
                buf[12] = 0x08; buf[13] = 0x00;
                eth_write_frame(s, buf, ETH_HDR_LEN + total);
            } else if (r >= IPV6_HDR_LEN && __atomic_load_n(&s->p2p_v6_active, __ATOMIC_ACQUIRE)
                    && (buf[ETH_HDR_LEN] >> 4) == 6
                    && memcmp(buf + ETH_HDR_LEN + 24, VDATA_LOCAL_IP6, 16) != 0
                    && rewrite_ipv6_prefix(buf + ETH_HDR_LEN, (size_t)r, 0,
                                           VDATA_V6_PREFIX, ETH_V6_PREFIX)) {
                memcpy(buf, s->client_mac, 6);
                memcpy(buf + 6, ETH_GW_MAC, 6);
                buf[12] = 0x86; buf[13] = 0xDD;
                size_t total = ipv6_length(buf + ETH_HDR_LEN, (size_t)r);
                eth_write_frame(s, buf, ETH_HDR_LEN + total);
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
    s.ra_tfd = timerfd_create(CLOCK_BOOTTIME, TFD_NONBLOCK | TFD_CLOEXEC);
    s.mtu = ((int)request[4] << 8) | request[5];
    if (s.mtu < IPV6_MIN_MTU || s.mtu > 1500) s.mtu = DEFAULT_MTU;
    memcpy(s.dns1, is_nonzero_bytes(request + 8, 4) ? (request + 8) : DEFAULT_DNS1, 4);
    memcpy(s.dns2, is_nonzero_bytes(request + 12, 4) ? (request + 12) : DEFAULT_DNS2, 4);
    memcpy(s.dns6, is_nonzero_bytes(request + 16, 16) ? (request + 16) : DEFAULT_DNS6, 16);
    memcpy(s.client_mac, client_mac, 6);
    pthread_mutex_init(&s.cfd_write_mtx, NULL);
    pthread_mutex_init(&s.ra_mtx, NULL);
    pthread_mutex_init(&s.eth_write_mtx, NULL);

    const uint8_t ready = 1;
    if (write_full(cfd, &ready, 1) < 0) {
        if (s.ra_tfd >= 0) close(s.ra_tfd);
        pthread_mutex_destroy(&s.cfd_write_mtx);
        pthread_mutex_destroy(&s.ra_mtx);
        pthread_mutex_destroy(&s.eth_write_mtx);
        close(cfd);
        return;
    }

    struct timeval rcv_tv = {.tv_sec = 0, .tv_usec = 0};
    setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &rcv_tv, sizeof(rcv_tv));
    struct timeval snd_tv = {.tv_sec = 5, .tv_usec = 0};
    setsockopt(cfd, SOL_SOCKET, SO_SNDTIMEO, &snd_tv, sizeof(snd_tv));

    drain_efd(g_client_stop_efd);
    pthread_t dp_tid;
    if (pthread_create(&dp_tid, NULL, eth_dataplane_thread, &s) != 0) {
        if (s.ra_tfd >= 0) close(s.ra_tfd);
        pthread_mutex_destroy(&s.cfd_write_mtx);
        pthread_mutex_destroy(&s.ra_mtx);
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
                len = (uint16_t)ipv4_length(frame + ETH_HDR_LEN, len);
                if (!len || !rewrite_ipv4_addr(frame + ETH_HDR_LEN, len, 0, BT_TAP_IP, ETH_CLIENT_IP)) continue;
                memcpy(frame, s.client_mac, 6);
                memcpy(frame + 6, ETH_GW_MAC, 6);
                frame[12] = 0x08; frame[13] = 0x00;
                eth_write_frame(&s, frame, ETH_HDR_LEN + len);
            }
        } else if (type == ETH_MSG_SET_P2P) {
            uint8_t ok = 0;
            __atomic_store_n(&s.p2p_active, 0, __ATOMIC_RELEASE);
            set_ipv6_active(&s, 0);
            if ((len == 32 || len == 80) && memchr(frame + ETH_HDR_LEN, 0, 16)
                    && memchr(frame + ETH_HDR_LEN + 16, 0, 16)) {
                char gw[16], iface[IFNAMSIZ], gw6[48];
                memcpy(gw, frame + ETH_HDR_LEN, 16);
                memcpy(iface, frame + ETH_HDR_LEN + 16, 16);
                gw6[0] = '\0';
                if (len == 80 && memchr(frame + ETH_HDR_LEN + 32, 0, 48)) {
                    memcpy(gw6, frame + ETH_HDR_LEN + 32, 48);
                    if (!is_valid_p2p_gateway6(gw6)) gw6[0] = '\0';
                }
                if (is_valid_p2p_gateway(gw) && is_valid_p2p_iface(iface)) {
                    int rc = run_route_helper(route_script, "apply-status", gw, iface, gw6);
                    if (rc >= 0) {
                        __atomic_store_n(&s.p2p_active, 1, __ATOMIC_RELEASE);
                        ok = 1;
                        if (rc == ROUTE_DUAL_STACK && gw6[0]) set_ipv6_active(&s, 1);
                    }
                }
            }
            if (!ok && run_route_helper(route_script, "clear", NULL, NULL, NULL) < 0) break;
            if (eth_send_ctrl(&s, ETH_MSG_SET_P2P, &ok, 1) < 0) break;
        } else if (type == ETH_MSG_CLEAR_P2P) {
            __atomic_store_n(&s.p2p_active, 0, __ATOMIC_RELEASE);
            set_ipv6_active(&s, 0);
            if (run_route_helper(route_script, "clear", NULL, NULL, NULL) < 0) break;
            uint8_t st = 0;
            if (eth_send_ctrl(&s, ETH_MSG_SET_P2P, &st, 1) < 0) break;
        }
    }

    __atomic_store_n(&s.stopping, 1, __ATOMIC_RELEASE);
    __atomic_store_n(&s.p2p_active, 0, __ATOMIC_RELEASE);
    set_ipv6_active(&s, 0);
    write_efd(g_client_stop_efd);
    shutdown(cfd, SHUT_RDWR);
    pthread_join(dp_tid, NULL);
    syslog(LOG_INFO, "session totals (packets/bytes) tun=%" PRIu64 "/%" PRIu64
           " tap=%" PRIu64 "/%" PRIu64 " bt-out=%" PRIu64 "/%" PRIu64 " write-drops=%" PRIu64,
           s.tun_packets, s.tun_bytes, s.tap_packets, s.tap_bytes, s.bt_packets, s.bt_bytes, s.write_drops);
    drain_efd(g_client_stop_efd);
    if (s.ra_tfd >= 0) close(s.ra_tfd);
    close(cfd);
    pthread_mutex_destroy(&s.cfd_write_mtx);
    pthread_mutex_destroy(&s.ra_mtx);
    pthread_mutex_destroy(&s.eth_write_mtx);
    run_route_helper(route_script, "clear", NULL, NULL, NULL);
}

static void serve_client(int cfd, const char *route_script) {
    int buf_sz = 262144;
    setsockopt(cfd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
    setsockopt(cfd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));

    struct timeval tv = {.tv_sec = 2, .tv_usec = 0};
    setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(cfd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    uint8_t request[32];
    if (read_full(cfd, request, sizeof(request)) < 0 || memcmp(request, ETH_MAGIC, 4) != 0) {
        close(cfd);
        return;
    }

    int mtu = ((int)request[4] << 8) | request[5];
    if (mtu < IPV6_MIN_MTU || mtu > 1500) mtu = DEFAULT_MTU;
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
    openlog("TabS9VDataBridge", LOG_PID, LOG_DAEMON);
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
        syslog(LOG_ERR, "eventfd: %s", strerror(errno));
        return 1;
    }

    g_tun_fd = open_tun_dev("vdata0", IFF_TUN);
    if (g_tun_fd < 0) return 1;

    if (run_route_helper(route_script, "init", NULL, NULL, NULL) < 0) return 1;

    int lfd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (lfd < 0) {
        syslog(LOG_ERR, "socket: %s", strerror(errno));
        return 1;
    }

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(BRIDGE_PORT);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        syslog(LOG_ERR, "bind: %s", strerror(errno));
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

    run_route_helper(route_script, "clear", NULL, NULL, NULL);
    close(lfd);
    close(g_tun_fd);
    close(g_client_stop_efd);
    close(g_term_efd);
    close(lock);
    return 0;
}

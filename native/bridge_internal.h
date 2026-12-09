#ifndef TABS9_BRIDGE_INTERNAL_H
#define TABS9_BRIDGE_INTERNAL_H

#include <pthread.h>
#include <stddef.h>
#include <stdint.h>

#define MAX_PKT 4096
#define ETH_HDR_LEN 14
#define IPV6_HDR_LEN 40
#define IPV6_MIN_MTU 1280
#define DEFAULT_MTU 1400
#define RA_ROUTER_LIFETIME 1800
#define RA_REFRESH_INTERVAL_SEC 600
#define BRIDGE_PORT 19949
#define APP_DIR "/data/user/0/local.tabs9.opluscompat"
#define SOCKET_PREFIX "tabs9.vdata."
#define REQUEST_ID_LEN 16

#define ETH_DEV_NAME "eth9"
#define ETH_MAGIC "ETH2"
#define ETH_MSG_BT_PKT 0x01
#define ETH_MSG_SET_P2P 0x02
#define ETH_MSG_CLEAR_P2P 0x03

extern const uint8_t BT_TAP_IP[4];
extern const uint8_t PEER_IP[4];
extern const uint8_t ETH_GW_MAC[6];
extern const uint8_t ETH_GW_IP[4];
extern const uint8_t ETH_CLIENT_IP[4];
extern const uint8_t ETH_MASK_IP[4];
extern const uint8_t DEFAULT_DNS1[4];
extern const uint8_t DEFAULT_DNS2[4];

/* Stateless 1:1 prefix translation: fd59:7ab9:1::<IID> (eth9) <-> fd59:7ab9::<IID> (vdata0). */
extern const uint8_t ETH_GW_LL[16];
extern const uint8_t ETH_V6_PREFIX[8];
extern const uint8_t VDATA_V6_PREFIX[8];
extern const uint8_t VDATA_LOCAL_IP6[16];
extern const uint8_t ALL_NODES_IP6[16];
extern const uint8_t ALL_NODES_MAC[6];
extern const uint8_t DEFAULT_DNS6[16];

struct eth_session {
    int cfd;
    int eth_fd;
    int ra_tfd;
    int mtu;
    uint8_t dns1[4];
    uint8_t dns2[4];
    uint8_t dns6[16];
    uint8_t client_mac[6];
    int p2p_active;
    int p2p_v6_active;
    int stopping;
    pthread_mutex_t ra_mtx;
    uint64_t tun_packets, tun_bytes, tap_packets, tap_bytes, bt_packets, bt_bytes;
    uint64_t write_drops;
    pthread_mutex_t cfd_write_mtx;
    pthread_mutex_t eth_write_mtx;
};

/* bridge_packet.c */
uint16_t inet_csum(const uint8_t *buf, size_t len);
uint16_t udp_ipv4_csum(const uint8_t src[4], const uint8_t dst[4],
                       const uint8_t *udp, size_t udp_len);
uint16_t icmpv6_csum(const uint8_t src[16], const uint8_t dst[16],
                     const uint8_t *icmp, size_t icmp_len);
int is_nonzero_bytes(const uint8_t *buf, size_t n);
int is_local_or_multicast_dst(const uint8_t dst[4]);
int is_local_or_multicast_dst6(const uint8_t dst[16]);
size_t ipv4_length(const uint8_t *pkt, size_t available);
int rewrite_ipv4_addr(uint8_t *pkt, size_t len, int is_src,
                       const uint8_t old_ip[4], const uint8_t new_ip[4]);
size_t ipv6_length(const uint8_t *pkt, size_t available);
int rewrite_ipv6_prefix(uint8_t *pkt, size_t len, int is_src,
                        const uint8_t old_prefix[8], const uint8_t new_prefix[8]);

/* bridge_l2.c */
void eth_send_ra(struct eth_session *s, const uint8_t dst_mac[6],
                 const uint8_t dst_ip6[16], uint16_t router_lifetime);
void eth_refresh_ra(struct eth_session *s, const uint8_t dst_mac[6], const uint8_t dst_ip6[16]);
int eth_try_handle_ndp(struct eth_session *s, const uint8_t *pkt, size_t len);
void eth_handle_arp(struct eth_session *s, const uint8_t *pkt, size_t len);
int eth_try_handle_dhcp(struct eth_session *s, const uint8_t *pkt, size_t len, size_t ihl);
void eth_try_handle_gw_icmp(struct eth_session *s, const uint8_t *pkt, size_t len, size_t ihl);

/* tabs9_p2p_bridge.c */
void eth_write_frame(struct eth_session *s, const uint8_t *frame, size_t len);

#endif

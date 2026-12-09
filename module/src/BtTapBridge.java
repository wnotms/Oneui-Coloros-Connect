package local.tabs9.opluscompat;

import android.os.SystemClock;
import android.util.Log;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.function.BooleanSupplier;

/**
 * Terminates ColorOS VirtualData's Bluetooth RFCOMM L2 TAP protocol ("bt-net-server")
 * using an L3 IPv4 <-> L2 Ethernet + ARP bridge with zero per-packet header allocation.
 */
final class BtTapBridge {
    interface Ipv4Consumer {
        void accept(byte[] buffer, int offset, int length) throws IOException;
    }

    private static final String TAG = "TabS9VDataEth";
    private static final byte MAGIC_0 = 116; // 't'
    private static final byte MAGIC_1 = 58;  // ':'
    private static final byte[] LOCAL_IP_BYTES = new byte[]{(byte) 192, (byte) 168, (byte) 199, 1};
    private static final byte[] PEER_IP_BYTES = new byte[]{(byte) 192, (byte) 168, (byte) 199, 2};
    private static final byte[] LOCAL_MAC = new byte[]{0x02, 0x54, 0x61, 0x62, 0x53, 0x39};
    private static final byte[] BROADCAST_MAC = new byte[]{
            (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
    private static final int ETH_HDR_LEN = 14;
    private static final int ETH_TYPE_IPV4 = 0x0800;
    private static final int ETH_TYPE_ARP = 0x0806;

    private final OutputStream btOut;
    private final Object writeLock = new Object();
    private final byte[] txHdrBuf = new byte[4 + ETH_HDR_LEN];
    private volatile byte[] peerMac;
    private long lastArpElapsed;
    private long txPackets;
    private long txBytes;

    BtTapBridge(OutputStream btOut) {
        this.btOut = btOut;
        txHdrBuf[0] = MAGIC_0;
        txHdrBuf[1] = MAGIC_1;
        System.arraycopy(LOCAL_MAC, 0, txHdrBuf, 10, 6);
    }

    void sendInitialArpRequest() {
        sendArpRequest();
    }

    void sendIpv4Packet(byte[] packet, int len) throws IOException {
        byte[] dst = peerMac;
        if (dst == null) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastArpElapsed > 1000L) {
                lastArpElapsed = now;
                sendArpRequest();
            }
            dst = BROADCAST_MAC;
        }
        sendEthernetFrame(dst, ETH_TYPE_IPV4, packet, 0, len);
        txPackets++;
        txBytes += len;
        if (txPackets == 1 || txPackets % 200 == 0) {
            Log.i(TAG, "TX eth->bt-tap packets=" + txPackets + " bytes=" + txBytes
                    + " dstMac=" + formatMac(dst));
        }
    }

    void runRxLoop(InputStream btIn, Ipv4Consumer ipv4Sink,
                   BooleanSupplier keepRunning) throws IOException {
        DataInputStream din = new DataInputStream(btIn);
        byte[] frame = new byte[65536];
        long rxPackets = 0;
        long rxBytes = 0;
        long otherFrames = 0;
        while (keepRunning.getAsBoolean()) {
            // Two-byte magic sync ('t', ':') that preserves overlapping 't','t',':' sequences.
            boolean seenMagic0 = false;
            while (true) {
                int b = din.read();
                if (b < 0) throw new IOException("EOF");
                if (seenMagic0 && (byte) b == MAGIC_1) break;
                seenMagic0 = ((byte) b == MAGIC_0);
            }

            int len = din.readUnsignedShort();
            if (len <= 0 || len > frame.length) {
                Log.w(TAG, "Invalid RX frame length=" + len);
                continue;
            }
            din.readFully(frame, 0, len);

            if (len < ETH_HDR_LEN) continue;
            learnPeerMac(frame);
            int ethType = ((frame[12] & 0xFF) << 8) | (frame[13] & 0xFF);

            if (ethType == ETH_TYPE_ARP && len >= ETH_HDR_LEN + 28) {
                handleArpFrame(frame);
                continue;
            }

            if (ethType == ETH_TYPE_IPV4 && len >= ETH_HDR_LEN + 20) {
                int ipLen = len - ETH_HDR_LEN;
                try {
                    ipv4Sink.accept(frame, ETH_HDR_LEN, ipLen);
                } catch (IOException writeErr) {
                    String msg = writeErr.getMessage();
                    if (msg != null && msg.contains("EINVAL")) {
                        Log.w(TAG, "Skipped EINVAL RX IPv4 packet len=" + ipLen);
                        continue;
                    }
                    throw writeErr;
                }
                rxPackets++;
                rxBytes += ipLen;
                if (rxPackets == 1 || rxPackets % 200 == 0) {
                    Log.i(TAG, "RX bt-tap->eth packets=" + rxPackets + " bytes=" + rxBytes);
                }
                continue;
            }

            otherFrames++;
            if (otherFrames <= 3) {
                Log.i(TAG, "Ignored non-IPv4 L2 frame ethType=0x"
                        + String.format("%04x", ethType) + " len=" + len);
            }
        }
    }

    private void handleArpFrame(byte[] frame) {
        int oper = ((frame[ETH_HDR_LEN + 6] & 0xFF) << 8) | (frame[ETH_HDR_LEN + 7] & 0xFF);
        if (oper == 1
                && frame[ETH_HDR_LEN + 24] == LOCAL_IP_BYTES[0]
                && frame[ETH_HDR_LEN + 25] == LOCAL_IP_BYTES[1]
                && frame[ETH_HDR_LEN + 26] == LOCAL_IP_BYTES[2]
                && frame[ETH_HDR_LEN + 27] == LOCAL_IP_BYTES[3]) {
            byte[] senderMac = new byte[6];
            byte[] senderIp = new byte[4];
            System.arraycopy(frame, ETH_HDR_LEN + 8, senderMac, 0, 6);
            System.arraycopy(frame, ETH_HDR_LEN + 14, senderIp, 0, 4);
            peerMac = senderMac;
            sendArpReply(senderMac, senderIp);
        } else if (oper == 2) {
            byte[] senderMac = new byte[6];
            System.arraycopy(frame, ETH_HDR_LEN + 8, senderMac, 0, 6);
            peerMac = senderMac;
            Log.i(TAG, "Received L2 ARP reply from phone MAC=" + formatMac(senderMac));
        }
    }

    private void sendEthernetFrame(byte[] dstMac, int ethType,
                                   byte[] payload, int offset, int length) throws IOException {
        int frameLen = ETH_HDR_LEN + length;
        synchronized (writeLock) {
            txHdrBuf[2] = (byte) ((frameLen >>> 8) & 0xFF);
            txHdrBuf[3] = (byte) (frameLen & 0xFF);
            System.arraycopy(dstMac, 0, txHdrBuf, 4, 6);
            txHdrBuf[16] = (byte) ((ethType >>> 8) & 0xFF);
            txHdrBuf[17] = (byte) (ethType & 0xFF);
            btOut.write(txHdrBuf, 0, txHdrBuf.length);
            btOut.write(payload, offset, length);
            btOut.flush();
        }
    }

    private void sendArpRequest() {
        try {
            byte[] arp = new byte[28];
            arp[0] = 0x00; arp[1] = 0x01;
            arp[2] = 0x08; arp[3] = 0x00;
            arp[4] = 6; arp[5] = 4;
            arp[6] = 0x00; arp[7] = 0x01;
            System.arraycopy(LOCAL_MAC, 0, arp, 8, 6);
            System.arraycopy(LOCAL_IP_BYTES, 0, arp, 14, 4);
            System.arraycopy(PEER_IP_BYTES, 0, arp, 24, 4);
            sendEthernetFrame(BROADCAST_MAC, ETH_TYPE_ARP, arp, 0, arp.length);
            Log.i(TAG, "Sent L2 ARP request for 192.168.199.2");
        } catch (IOException error) {
            Log.w(TAG, "Failed to send ARP request: " + error.getMessage());
        }
    }

    private void sendArpReply(byte[] targetMac, byte[] targetIp) {
        try {
            byte[] arp = new byte[28];
            arp[0] = 0x00; arp[1] = 0x01;
            arp[2] = 0x08; arp[3] = 0x00;
            arp[4] = 6; arp[5] = 4;
            arp[6] = 0x00; arp[7] = 0x02;
            System.arraycopy(LOCAL_MAC, 0, arp, 8, 6);
            System.arraycopy(LOCAL_IP_BYTES, 0, arp, 14, 4);
            System.arraycopy(targetMac, 0, arp, 18, 6);
            System.arraycopy(targetIp, 0, arp, 24, 4);
            sendEthernetFrame(targetMac, ETH_TYPE_ARP, arp, 0, arp.length);
            Log.i(TAG, "Sent L2 ARP reply to " + formatMac(targetMac));
        } catch (IOException error) {
            Log.w(TAG, "Failed to send ARP reply: " + error.getMessage());
        }
    }

    private void learnPeerMac(byte[] frame) {
        if ((frame[6] & 0x01) != 0) return;
        byte[] current = peerMac;
        if (current != null) {
            boolean same = true;
            for (int i = 0; i < 6; i++) {
                if (current[i] != frame[6 + i]) {
                    same = false;
                    break;
                }
            }
            if (same) return;
        }
        byte[] mac = new byte[6];
        System.arraycopy(frame, 6, mac, 0, 6);
        peerMac = mac;
        Log.i(TAG, "Learned phone bt-vnet MAC=" + formatMac(mac));
    }

    private static String formatMac(byte[] mac) {
        if (mac == null || mac.length < 6) return "null";
        return String.format("%02x:%02x:%02x:%02x:%02x:%02x",
                mac[0] & 0xFF, mac[1] & 0xFF, mac[2] & 0xFF,
                mac[3] & 0xFF, mac[4] & 0xFF, mac[5] & 0xFF);
    }
}

package local.tabs9.opluscompat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal, zero-dependency Protobuf wire encoder/decoder for ColorOS VirtualData
 * ("datashred") control-plane messages. Uses single-pass structured decoders and
 * strict protobuf semantics (last-one-wins scalar merge, valid field numbers 1..2^29-1).
 */
final class MiniProtobuf {
    private static final int MAX_FIELD_NUMBER = (1 << 29) - 1;

    private MiniProtobuf() {}

    static final class MasterNetworkInfo {
        final int slotId;
        final List<String> cellAddrs;
        final List<String> dnses;
        final List<String> gateways;
        final int cellMtu;
        final String dataChannelAddr;
        final int dataChannelMtu;
        final int cid;
        final int protoType;
        final String dataChannelAddrV6;

        MasterNetworkInfo(int slotId, List<String> cellAddrs, List<String> dnses,
                          List<String> gateways, int cellMtu, String dataChannelAddr,
                          int dataChannelMtu, int cid, int protoType, String dataChannelAddrV6) {
            this.slotId = slotId;
            this.cellAddrs = cellAddrs;
            this.dnses = dnses;
            this.gateways = gateways;
            this.cellMtu = cellMtu;
            this.dataChannelAddr = dataChannelAddr;
            this.dataChannelMtu = dataChannelMtu;
            this.cid = cid;
            this.protoType = protoType;
            this.dataChannelAddrV6 = dataChannelAddrV6;
        }
    }

    static byte[] encodeShareConfirmRsp(boolean allow) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4);
        writeVarintField(out, 1, allow ? 1 : 0);
        return out.toByteArray();
    }

    static byte[] encodeSlaveShareConfirmUpdate(int slotId, boolean allow) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8);
        writeVarintField(out, 1, slotId);
        writeVarintField(out, 2, allow ? 1 : 0);
        return out.toByteArray();
    }

    static byte[] encodeNetworkInfoResp(int slotId, int code) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8);
        writeVarintField(out, 1, slotId);
        writeVarintField(out, 2, code);
        return out.toByteArray();
    }

    static byte[] encodeSlaveMasterDataChannelMsg(boolean requireChl, int channelType, boolean force) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8);
        writeVarintField(out, 1, requireChl ? 1 : 0);
        writeVarintField(out, 2, channelType);
        writeVarintField(out, 3, force ? 1 : 0);
        return out.toByteArray();
    }

    static byte[] encodeRemoteDataChlMacAddr(int chlType, String macAddr) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(24);
        writeVarintField(out, 1, chlType);
        if (macAddr != null) writeStringField(out, 2, macAddr);
        return out.toByteArray();
    }

    static byte[] encodeSlaveIpv6Sync(List<String> ipv6Addrs, byte[] p2pMac) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        if (ipv6Addrs != null) {
            for (String addr : ipv6Addrs) {
                if (addr != null && !addr.isEmpty()) writeStringField(out, 1, addr);
            }
        }
        if (p2pMac != null && p2pMac.length > 0) writeBytesField(out, 2, p2pMac);
        return out.toByteArray();
    }

    static byte[] encodeShareDataChange(boolean connected, String reason) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(20);
        writeVarintField(out, 1, connected ? 1 : 0);
        if (reason != null && !reason.isEmpty()) writeStringField(out, 2, reason);
        return out.toByteArray();
    }

    static byte[] encodeSlaveConfigStatus(boolean wifiEnabled, boolean wifiConnected,
                                          boolean shareNetEnabled, boolean screenOn) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(24);
        writeVarintField(out, 1, 0);                        // airplaneEnabled = false
        writeVarintField(out, 2, wifiEnabled ? 1 : 0);      // wifiEnabled
        writeVarintField(out, 3, 0);                        // wifiApEnabled = false
        writeVarintField(out, 4, wifiConnected ? 1 : 0);    // wifiConnected
        writeVarintField(out, 5, 1);                        // dataEnabled = true
        writeVarintField(out, 6, shareNetEnabled ? 1 : 0);  // shareEnabled
        writeVarintField(out, 7, screenOn ? 1 : 0);         // screenOn
        writeVarintField(out, 8, 1);                        // d2dSupported = true
        return out.toByteArray();
    }

    static final class RemoteConfigStatus {
        final boolean airplaneEnabled;
        final boolean wifiEnabled;
        final boolean wifiApEnabled;
        final boolean wifiConnected;
        final boolean dataEnabled;
        final boolean shareEnabled;
        final boolean screenOn;
        final boolean d2dSupported;

        RemoteConfigStatus(boolean airplaneEnabled, boolean wifiEnabled, boolean wifiApEnabled,
                           boolean wifiConnected, boolean dataEnabled, boolean shareEnabled,
                           boolean screenOn, boolean d2dSupported) {
            this.airplaneEnabled = airplaneEnabled;
            this.wifiEnabled = wifiEnabled;
            this.wifiApEnabled = wifiApEnabled;
            this.wifiConnected = wifiConnected;
            this.dataEnabled = dataEnabled;
            this.shareEnabled = shareEnabled;
            this.screenOn = screenOn;
            this.d2dSupported = d2dSupported;
        }

        boolean isP2pAvailable() {
            return !airplaneEnabled && wifiEnabled && !wifiApEnabled && d2dSupported;
        }

        @Override
        public String toString() {
            return "airplane=" + airplaneEnabled + " wifi=" + wifiEnabled + " ap=" + wifiApEnabled
                    + " wifiConn=" + wifiConnected + " data=" + dataEnabled + " share=" + shareEnabled
                    + " screenOn=" + screenOn + " d2d=" + d2dSupported;
        }
    }

    /** Single-pass decoder for RemoteConfigStatus. */
    static RemoteConfigStatus parseRemoteConfigStatus(byte[] data) {
        long f1 = 0, f2 = 0, f3 = 0, f4 = 0, f5 = 0, f6 = 0, f7 = 1, f8 = 0;
        if (data != null) {
            Reader in = new Reader(data);
            while (in.next()) {
                if (in.wire == 0) {
                    switch (in.field) {
                        case 1: f1 = in.value; break; case 2: f2 = in.value; break;
                        case 3: f3 = in.value; break; case 4: f4 = in.value; break;
                        case 5: f5 = in.value; break; case 6: f6 = in.value; break;
                        case 7: f7 = in.value; break; case 8: f8 = in.value; break;
                        default: break;
                    }
                }
            }
        }
        return new RemoteConfigStatus(
                f1 != 0, f2 != 0, f3 != 0, f4 != 0, f5 != 0, f6 != 0, f7 != 0, f8 != 0);
    }

    /** Single-pass formatter for RemoteConfigStatus (8x fewer wire scans). */
    static String formatRemoteConfigStatus(byte[] data) {
        return parseRemoteConfigStatus(data).toString();
    }

    /** Single-pass decoder for MasterSlaveNetworkInfoUpdate (10x fewer wire scans). */
    static MasterNetworkInfo parseMasterNetworkInfo(byte[] data) {
        int slotId = 0, cellMtu = 1400, chlMtu = 1400, cid = 0, protoType = 0;
        String chlAddr = "", chlAddrV6 = "";
        List<String> cellAddrs = new ArrayList<>(2);
        List<String> dnses = new ArrayList<>(4);
        List<String> gateways = new ArrayList<>(2);
        if (data != null) {
            Reader in = new Reader(data);
            while (in.next()) {
                if (in.wire == 0) {
                    switch (in.field) {
                        case 1: slotId = (int) in.value; break;
                        case 5: cellMtu = (int) in.value; break;
                        case 7: chlMtu = (int) in.value; break;
                        case 8: cid = (int) in.value; break;
                        case 9: protoType = (int) in.value; break;
                        default: break;
                    }
                } else if (in.wire == 2) {
                    switch (in.field) {
                        case 2: cellAddrs.add(in.string()); break;
                        case 3: dnses.add(in.string()); break;
                        case 4: gateways.add(in.string()); break;
                        case 6: chlAddr = in.string(); break;
                        case 10: chlAddrV6 = in.string(); break;
                        default: break;
                    }
                }
            }
        }
        return new MasterNetworkInfo(slotId, cellAddrs, dnses, gateways,
                cellMtu, chlAddr, chlMtu, cid, protoType, chlAddrV6);
    }

    private static void writeTag(ByteArrayOutputStream out, int fieldNumber, int wireType) {
        if (fieldNumber < 1 || fieldNumber > MAX_FIELD_NUMBER) {
            throw new IllegalArgumentException("Invalid protobuf fieldNumber: " + fieldNumber);
        }
        writeRawVarint(out, ((long) fieldNumber << 3) | wireType);
    }

    static void writeVarintField(ByteArrayOutputStream out, int fieldNumber, long value) {
        writeTag(out, fieldNumber, 0);
        writeRawVarint(out, value);
    }

    static void writeStringField(ByteArrayOutputStream out, int fieldNumber, String value) {
        writeBytesField(out, fieldNumber, value.getBytes(StandardCharsets.UTF_8));
    }

    static void writeBytesField(ByteArrayOutputStream out, int fieldNumber, byte[] bytes) {
        writeTag(out, fieldNumber, 2);
        writeRawVarint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeRawVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
    }

    /** Protobuf scalar merge semantics: last occurrence on the wire wins. */
    static long readVarintField(byte[] data, int targetField, long defaultValue) {
        if (data == null) return defaultValue;
        Reader in = new Reader(data);
        long result = defaultValue;
        while (in.next()) {
            if (in.field == targetField && in.wire == 0) result = in.value;
        }
        return result;
    }

    /** Protobuf scalar merge semantics: last occurrence on the wire wins. */
    static String readStringField(byte[] data, int targetField) {
        if (data == null) return "";
        Reader in = new Reader(data);
        String result = "";
        while (in.next()) {
            if (in.field == targetField && in.wire == 2) result = in.string();
        }
        return result;
    }

    static List<String> readStringFields(byte[] data, int targetField) {
        List<String> result = new ArrayList<>();
        if (data == null) return result;
        Reader in = new Reader(data);
        while (in.next()) {
            if (in.field == targetField && in.wire == 2) result.add(in.string());
        }
        return result;
    }

    private static final class Reader {
        final byte[] data;
        int pos, field, wire, offset, length;
        long value;

        Reader(byte[] data) { this.data = data; }

        String string() {
            return new String(data, offset, length, StandardCharsets.UTF_8);
        }

        boolean next() {
            if (pos == data.length) return false;
            long tag = varint();
            if (tag < 8 || tag > 0xffffffffL) throw new IllegalArgumentException("Invalid protobuf tag");
            field = (int) (tag >>> 3);
            wire = (int) tag & 7;
            switch (wire) {
                case 0: value = varint(); break;
                case 1: skip(8); break;
                case 2: skip(varint()); break;
                case 5: skip(4); break;
                default: throw new IllegalArgumentException("Unsupported protobuf wire type");
            }
            return true;
        }

        private void skip(long count) {
            if (count < 0 || count > data.length - pos) throw new IllegalArgumentException("Invalid protobuf length");
            offset = pos;
            length = (int) count;
            pos += length;
        }

        private long varint() {
            long result = 0;
            for (int shift = 0; shift < 64 && pos < data.length; shift += 7) {
                int b = data[pos++] & 0xff;
                if (shift == 63 && b > 1) break;
                result |= (long) (b & 0x7f) << shift;
                if (b < 128) return result;
            }
            throw new IllegalArgumentException("Invalid protobuf varint");
        }
    }
}

package local.tabs9.opluscompat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal, zero-dependency Protobuf wire encoder/decoder for ColorOS VirtualData
 * ("datashred") control-plane messages.
 */
final class MiniProtobuf {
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
                if (addr != null && !addr.isEmpty()) {
                    writeStringField(out, 1, addr);
                }
            }
        }
        if (p2pMac != null && p2pMac.length > 0) {
            writeBytesField(out, 2, p2pMac);
        }
        return out.toByteArray();
    }

    static byte[] encodeShareDataChange(boolean connected, String reason) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(20);
        writeVarintField(out, 1, connected ? 1 : 0);
        if (reason != null && !reason.isEmpty()) writeStringField(out, 2, reason);
        return out.toByteArray();
    }

    static byte[] encodeSlaveConfigStatus(boolean wifiEnabled, boolean wifiConnected, boolean shareNetEnabled) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(24);
        writeVarintField(out, 1, 0);                        // airplaneEnabled = false
        writeVarintField(out, 2, wifiEnabled ? 1 : 0);      // wifiEnabled
        writeVarintField(out, 3, 0);                        // wifiApEnabled = false
        writeVarintField(out, 4, wifiConnected ? 1 : 0);    // wifiConnected
        writeVarintField(out, 5, 1);                        // dataEnabled = true
        writeVarintField(out, 6, shareNetEnabled ? 1 : 0);  // shareEnabled
        writeVarintField(out, 7, 1);                        // screenOn = true
        writeVarintField(out, 8, 1);                        // d2dSupported = true
        return out.toByteArray();
    }

    static String formatRemoteConfigStatus(byte[] data) {
        return "airplane=" + (readVarintField(data, 1, 0) != 0)
                + " wifi=" + (readVarintField(data, 2, 0) != 0)
                + " ap=" + (readVarintField(data, 3, 0) != 0)
                + " wifiConn=" + (readVarintField(data, 4, 0) != 0)
                + " data=" + (readVarintField(data, 5, 0) != 0)
                + " share=" + (readVarintField(data, 6, 0) != 0)
                + " screenOn=" + (readVarintField(data, 7, 1) != 0)
                + " d2d=" + (readVarintField(data, 8, 0) != 0);
    }

    static MasterNetworkInfo parseMasterNetworkInfo(byte[] data) {
        return new MasterNetworkInfo(
                (int) readVarintField(data, 1, 0),
                readStringFields(data, 2),
                readStringFields(data, 3),
                readStringFields(data, 4),
                (int) readVarintField(data, 5, 1400),
                readStringField(data, 6),
                (int) readVarintField(data, 7, 1400),
                (int) readVarintField(data, 8, 0),
                (int) readVarintField(data, 9, 0),
                readStringField(data, 10));
    }

    static void writeVarintField(ByteArrayOutputStream out, int fieldNumber, long value) {
        writeRawVarint(out, ((long) fieldNumber << 3));
        writeRawVarint(out, value);
    }

    static void writeStringField(ByteArrayOutputStream out, int fieldNumber, String value) {
        writeBytesField(out, fieldNumber, value.getBytes(StandardCharsets.UTF_8));
    }

    static void writeBytesField(ByteArrayOutputStream out, int fieldNumber, byte[] bytes) {
        writeRawVarint(out, ((long) fieldNumber << 3) | 2L);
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

    static long readVarintField(byte[] data, int targetField, long defaultValue) {
        if (data == null) return defaultValue;
        Reader in = new Reader(data);
        long result = defaultValue;
        boolean found = false;
        while (in.next()) {
            if (!found && in.field == targetField && in.wire == 0) {
                result = in.value;
                found = true;
            }
        }
        return result;
    }

    static String readStringField(byte[] data, int targetField) {
        List<String> list = readStringFields(data, targetField);
        return list.isEmpty() ? "" : list.get(0);
    }

    static List<String> readStringFields(byte[] data, int targetField) {
        List<String> result = new ArrayList<>();
        if (data == null) return result;
        Reader in = new Reader(data);
        while (in.next()) {
            if (in.field == targetField && in.wire == 2) {
                result.add(new String(data, in.offset, in.length, StandardCharsets.UTF_8));
            }
        }
        return result;
    }

    private static final class Reader {
        final byte[] data;
        int pos, field, wire, offset, length;
        long value;

        Reader(byte[] data) { this.data = data; }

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

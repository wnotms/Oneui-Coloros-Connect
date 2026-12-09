package local.tabs9.opluscompat;

/**
 * Wire-format codec for ColorOS VirtualComm DMTP (0x55) and DcPackage (0x56) frames.
 * Uses direct little-endian array operations (zero ByteBuffer allocation) and strict bounds checks.
 */
final class VirtualCommProtocol {
    static final byte MAGIC_DMTP_FRAME = 85;  // 0x55
    static final byte MAGIC_DC_PACKAGE = 86;  // 0x56
    static final int MAX_PAYLOAD_SIZE = 0xFFFF;

    static final byte DCP_CMD_PUBLISH = 60;
    static final byte DCP_CMD_ACK = 61;
    static final byte DCP_CMD_RESPONSE = 63;
    static final byte DCP_CMD_DETECT = 64;
    static final byte DCP_CMD_DETECT_ACK = 65;
    static final byte DCP_CMD_ACTIVE_TRANSPORT = 66;
    static final byte DCP_CMD_ACTIVE_TRANSPORT_ACK = 67;
    static final byte DCP_CMD_PROBE = 68;
    static final byte DCP_CMD_PROBE_ACK = 69;

    // Verified live against ColorOS (commcenterd):
    // topicId = business ID: 2=ril0, 3=ril1, 5=imsril0, 6=imsril1, 7=datashred, 8=phone
    static final byte TOPIC_DATASHRED = 7;

    private static final byte[] EMPTY = new byte[0];

    private VirtualCommProtocol() {}

    private static short getShortLE(byte[] b, int off) {
        return (short) ((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8));
    }

    private static void putShortLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    static final class DmtpFrame {
        final byte topicId, businessId, msgType;
        final short reply, serial, msgId;
        final byte[] payload;

        DmtpFrame(byte topicId, byte businessId, byte msgType, short reply,
                  short serial, short msgId, byte[] payload) {
            this.topicId = topicId;
            this.businessId = businessId;
            this.msgType = msgType;
            this.reply = reply;
            this.serial = serial;
            this.msgId = msgId;
            this.payload = payload;
        }
    }

    static final class DcPackage {
        final byte cmd, topicId;
        final short connId, serial, msgId, additional;
        final byte[] payload;

        DcPackage(byte cmd, byte topicId, short connId, short serial,
                  short msgId, short additional, byte[] payload) {
            this.cmd = cmd;
            this.topicId = topicId;
            this.connId = connId;
            this.serial = serial;
            this.msgId = msgId;
            this.additional = additional;
            this.payload = payload;
        }
    }

    static final class Capability {
        final boolean callShared, smsShared, dataShared, screenOn;
        final int forbidFlag;

        Capability(boolean callShared, boolean smsShared, boolean dataShared,
                   boolean screenOn, int forbidFlag) {
            this.callShared = callShared;
            this.smsShared = smsShared;
            this.dataShared = dataShared;
            this.screenOn = screenOn;
            this.forbidFlag = forbidFlag;
        }
    }

    /** Wire layout (12B): [0]=0x55 [1..2]=len [3]=topic [4]=biz [5]=type [6..7]=reply [8..9]=serial [10..11]=msgId */
    static DmtpFrame parseDmtpFrame(byte[] raw) {
        if (raw == null || raw.length < 12 || raw[0] != MAGIC_DMTP_FRAME) return null;
        int length = getShortLE(raw, 1) & 0xFFFF;
        if (length > raw.length - 12) return null;
        byte[] payload;
        if (length == 0) {
            payload = EMPTY;
        } else {
            payload = new byte[length];
            System.arraycopy(raw, 12, payload, 0, length);
        }
        return new DmtpFrame(raw[3], raw[4], raw[5],
                getShortLE(raw, 6), getShortLE(raw, 8), getShortLE(raw, 10), payload);
    }

    static byte[] encodeDmtpFrame(byte topicId, byte businessId, byte msgType,
                                  short reply, short serial, short msgId, byte[] data) {
        int len = data == null ? 0 : data.length;
        if (len > MAX_PAYLOAD_SIZE) {
            throw new IllegalArgumentException("DMTP payload exceeds 65535 bytes: " + len);
        }
        byte[] out = new byte[12 + len];
        out[0] = MAGIC_DMTP_FRAME;
        putShortLE(out, 1, len);
        out[3] = topicId;
        out[4] = businessId;
        out[5] = msgType;
        putShortLE(out, 6, reply);
        putShortLE(out, 8, serial);
        putShortLE(out, 10, msgId);
        if (len > 0) System.arraycopy(data, 0, out, 12, len);
        return out;
    }

    /** Wire layout (13B): [0]=0x56 [1]=cmd [2]=topic [3..4]=connId [5..6]=serial [7..8]=msgId [9..10]=add [11..12]=len */
    static DcPackage parseDcPackage(byte[] raw) {
        if (raw == null || raw.length < 13 || raw[0] != MAGIC_DC_PACKAGE) return null;
        int dataLen = getShortLE(raw, 11) & 0xFFFF;
        if (dataLen > raw.length - 13) return null;
        byte[] payload;
        if (dataLen == 0) {
            payload = EMPTY;
        } else {
            payload = new byte[dataLen];
            System.arraycopy(raw, 13, payload, 0, dataLen);
        }
        return new DcPackage(raw[1], raw[2],
                getShortLE(raw, 3), getShortLE(raw, 5),
                getShortLE(raw, 7), getShortLE(raw, 9), payload);
    }

    static byte[] encodeDcPackage(byte cmd, byte topicId, short connId, short serial,
                                  short msgId, short additional, byte[] data) {
        int len = data == null ? 0 : data.length;
        if (len > MAX_PAYLOAD_SIZE) {
            throw new IllegalArgumentException("DC payload exceeds 65535 bytes: " + len);
        }
        byte[] out = new byte[13 + len];
        out[0] = MAGIC_DC_PACKAGE;
        out[1] = cmd;
        out[2] = topicId;
        putShortLE(out, 3, connId);
        putShortLE(out, 5, serial);
        putShortLE(out, 7, msgId);
        putShortLE(out, 9, additional);
        putShortLE(out, 11, len);
        if (len > 0) System.arraycopy(data, 0, out, 13, len);
        return out;
    }

    static byte[] encodeDcAck(short ackSerial, short nextExpected) {
        byte[] out = new byte[17];
        out[0] = MAGIC_DC_PACKAGE;
        out[1] = DCP_CMD_ACK;
        putShortLE(out, 11, 4);
        putShortLE(out, 13, ackSerial);
        putShortLE(out, 15, nextExpected);
        return out;
    }

    /** Wire layout (8B): [0]=call [1]=sms [2]=data [3]=screenOn [4..7]=forbidFlag(LE int) */
    static Capability parseCapability(byte[] payload) {
        if (payload == null || payload.length < 8) return null;
        int forbid = (payload[4] & 0xFF)
                | ((payload[5] & 0xFF) << 8)
                | ((payload[6] & 0xFF) << 16)
                | ((payload[7] & 0xFF) << 24);
        return new Capability(payload[0] == 1, payload[1] == 1, payload[2] == 1,
                payload[3] == 1, forbid);
    }

    static byte[] encodeCapability(boolean call, boolean sms, boolean data,
                                   boolean screenOn, int forbidFlag) {
        return new byte[]{
                call ? (byte) 1 : (byte) 0,
                sms ? (byte) 1 : (byte) 0,
                data ? (byte) 1 : (byte) 0,
                screenOn ? (byte) 1 : (byte) 0,
                (byte) (forbidFlag & 0xFF),
                (byte) ((forbidFlag >>> 8) & 0xFF),
                (byte) ((forbidFlag >>> 16) & 0xFF),
                (byte) ((forbidFlag >>> 24) & 0xFF)
        };
    }
}

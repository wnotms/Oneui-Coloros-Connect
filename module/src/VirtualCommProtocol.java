package local.tabs9.opluscompat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Wire-format codec for ColorOS VirtualComm DMTP (0x55) and DcPackage (0x56) frames.
 */
final class VirtualCommProtocol {
    static final byte MAGIC_DMTP_FRAME = 85;  // 0x55
    static final byte MAGIC_DC_PACKAGE = 86;  // 0x56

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

    private VirtualCommProtocol() {}

    static final class DmtpFrame {
        final byte topicId;
        final byte businessId;
        final byte msgType;
        final short reply;
        final short serial;
        final short msgId;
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
        final byte cmd;
        final byte topicId;
        final short connId;
        final short serial;
        final short msgId;
        final short additional;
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
        final boolean callShared;
        final boolean smsShared;
        final boolean dataShared;
        final boolean screenOn;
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

    static DmtpFrame parseDmtpFrame(byte[] raw) {
        if (raw == null || raw.length < 12 || raw[0] != MAGIC_DMTP_FRAME) return null;
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        buf.get(); // magic
        short dataSize = buf.getShort();
        byte topicId = buf.get();
        byte businessId = buf.get();
        byte msgType = buf.get();
        short reply = buf.getShort();
        short serial = buf.getShort();
        short msgId = buf.getShort();
        int length = dataSize & 0xffff;
        if (length > raw.length - 12) return null;
        byte[] payload = new byte[length];
        if (payload.length > 0) {
            System.arraycopy(raw, 12, payload, 0, payload.length);
        }
        return new DmtpFrame(topicId, businessId, msgType, reply, serial, msgId, payload);
    }

    static byte[] encodeDmtpFrame(byte topicId, byte businessId, byte msgType,
                                  short reply, short serial, short msgId, byte[] data) {
        byte[] payload = data != null ? data : new byte[0];
        ByteBuffer buf = ByteBuffer.allocate(12 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(MAGIC_DMTP_FRAME);
        buf.putShort((short) payload.length);
        buf.put(topicId);
        buf.put(businessId);
        buf.put(msgType);
        buf.putShort(reply);
        buf.putShort(serial);
        buf.putShort(msgId);
        if (payload.length > 0) buf.put(payload);
        return buf.array();
    }

    static DcPackage parseDcPackage(byte[] raw) {
        if (raw == null || raw.length < 13 || raw[0] != MAGIC_DC_PACKAGE) return null;
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        buf.get(); // magic
        byte cmd = buf.get();
        byte topicId = buf.get();
        short connId = buf.getShort();
        short serial = buf.getShort();
        short msgId = buf.getShort();
        short additional = buf.getShort();
        int dataLen = buf.getShort() & 0xFFFF;
        if (dataLen > raw.length - 13) return null;
        byte[] payload = new byte[dataLen];
        if (payload.length > 0) {
            System.arraycopy(raw, 13, payload, 0, payload.length);
        }
        return new DcPackage(cmd, topicId, connId, serial, msgId, additional, payload);
    }

    static byte[] encodeDcPackage(byte cmd, byte topicId, short connId, short serial,
                                  short msgId, short additional, byte[] data) {
        int len = data == null ? 0 : data.length;
        ByteBuffer buf = ByteBuffer.allocate(13 + len).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(MAGIC_DC_PACKAGE);
        buf.put(cmd);
        buf.put(topicId);
        buf.putShort(connId);
        buf.putShort(serial);
        buf.putShort(msgId);
        buf.putShort(additional);
        buf.putShort((short) len);
        if (len > 0) buf.put(data);
        return buf.array();
    }

    static byte[] encodeDcAck(short ackSerial, short nextExpected) {
        ByteBuffer ack = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        ack.putShort(ackSerial);
        ack.putShort(nextExpected);
        return encodeDcPackage(DCP_CMD_ACK, (byte) 0, (short) 0, (short) 0, (short) 0, (short) 0, ack.array());
    }

    static Capability parseCapability(byte[] payload) {
        if (payload == null || payload.length < 8) return null;
        ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        boolean call = b.get() == 1;
        boolean sms = b.get() == 1;
        boolean data = b.get() == 1;
        boolean screenOn = b.get() == 1;
        int forbid = b.getInt();
        return new Capability(call, sms, data, screenOn, forbid);
    }

    static byte[] encodeCapability(boolean call, boolean sms, boolean data,
                                   boolean screenOn, int forbidFlag) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        b.put(call ? (byte) 1 : (byte) 0);
        b.put(sms ? (byte) 1 : (byte) 0);
        b.put(data ? (byte) 1 : (byte) 0);
        b.put(screenOn ? (byte) 1 : (byte) 0);
        b.putInt(forbidFlag);
        return b.array();
    }
}

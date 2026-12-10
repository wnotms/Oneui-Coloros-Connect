package local.tabs9.opluscompat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.Random;
import java.util.Set;

/**
 * Executable formal state-space proofs & property-based tests covering every Java bug
 * fixed across v1.0.0..v1.3.1 + DFS Phase 1 + newly discovered invariant counterexamples.
 * Run with: java -ea ... local.tabs9.opluscompat.PropertyTests
 */
public final class PropertyTests {
    private static final long SEED = 0x5A7590C010203041L;

    public static void main(String[] args) throws Exception {
        if (!PropertyTests.class.desiredAssertionStatus()) {
            throw new IllegalStateException("Run PropertyTests with java -ea");
        }
        proveGatewayCommandsExhaustive();
        propMiniProtobuf();
        propVirtualCommProtocol();
        propCompatSupportAndPrefs();
        propBtTapFramingResync();
        propHookLookup();
        propDfsPeerHansKeepAlive();
        propBleScanPowerOptimizer();
        System.out.println("ALL JAVA PROOFS & PROPERTY TESTS PASSED.");
    }

    /**
     * Exhaustive BFS model check over the GatewayCommands finite state machine
     * (states: awaiting in {F,T} x sent in {null,A,B} x applied in {null,A,B}),
     * verifying all safety invariants plus value-equality deduplication.
     */
    private static void proveGatewayCommandsExhaustive() {
        String[] targets = {null, "A", "B"};
        Set<String> visited = new HashSet<>();
        Queue<int[]> queue = new ArrayDeque<>();
        // State tuple: [awaiting(0/1), sentIdx(0..2), appliedIdx(0..2)]
        queue.add(new int[]{0, 0, 0});
        visited.add("0,0,0");
        int transitions = 0;

        while (!queue.isEmpty()) {
            int[] st = queue.poll();
            for (int d = 0; d < targets.length; d++) {
                GatewayCommands<String> gc = hydrateGateway(st, targets);
                String desired = targets[d] == null ? null : new String(targets[d]); // distinct instance!
                boolean began = gc.begin(desired);
                // Invariant 1: never start a second in-flight command; never send duplicate equal target.
                boolean expectedBegin = (st[0] == 0) && !Objects.equals(targets[st[2]], desired);
                assert began == expectedBegin : "begin mismatch at state " + Arrays.toString(st) + " d=" + d;
                if (began) {
                    assert gc.awaitingReply();
                    int[] next = {1, d, st[2]};
                    String key = next[0] + "," + next[1] + "," + next[2];
                    if (visited.add(key)) queue.add(next);
                }
                transitions++;
            }
            if (st[0] == 1) {
                for (int act = 0; act <= 1; act++) {
                    GatewayCommands<String> gc = hydrateGateway(st, targets);
                    String completed = gc.acknowledge(act == 1);
                    // Invariant 2: acknowledge returns exact sent target and clears awaitingReply.
                    assert Objects.equals(completed, targets[st[1]]);
                    assert !gc.awaitingReply();
                    int nextApplied = (act == 1) ? st[1] : 0;
                    int[] next = {0, 0, nextApplied};
                    String key = next[0] + "," + next[1] + "," + next[2];
                    if (visited.add(key)) queue.add(next);
                    transitions++;
                }
            } else {
                // Invariant 3: unsolicited reply MUST throw IllegalStateException.
                GatewayCommands<String> gc = hydrateGateway(st, targets);
                boolean threw = false;
                try { gc.acknowledge(true); } catch (IllegalStateException ok) { threw = true; }
                assert threw;
            }
        }
        assert visited.size() == 9; // 3 idle states (applied in {null,A,B}) + 6 awaiting states (sent != applied)
        System.out.println("PROVED [1/8]: GatewayCommands FSM exhaustive BFS (" + visited.size()
                + " reachable states, " + transitions + " transitions, value-equality dedup)");
    }

    private static GatewayCommands<String> hydrateGateway(int[] st, String[] targets) {
        GatewayCommands<String> gc = new GatewayCommands<>();
        if (st[2] != 0) {
            assert gc.begin(targets[st[2]]);
            gc.acknowledge(true);
        }
        if (st[0] == 1) {
            assert gc.begin(targets[st[1]]);
        }
        return gc;
    }

    private static void propMiniProtobuf() {
        Random rng = new Random(SEED);

        // Counterexample regressions: invalid field numbers rejected, canonical 10th byte, last-one-wins.
        ByteArrayOutputStream bad = new ByteArrayOutputStream();
        for (int invalidField : new int[]{0, -1, Integer.MIN_VALUE, 1 << 29, Integer.MAX_VALUE}) {
            boolean threw = false;
            try { MiniProtobuf.writeVarintField(bad, invalidField, 1); }
            catch (IllegalArgumentException ok) { threw = true; }
            assert threw : "Accepted invalid fieldNumber=" + invalidField;
        }
        // Non-canonical 10th varint byte (0x02 at shift 63) must throw
        byte[] nonCanonical = new byte[]{0x08, (byte)0x80,(byte)0x80,(byte)0x80,(byte)0x80,(byte)0x80,
                (byte)0x80,(byte)0x80,(byte)0x80,(byte)0x80, 0x02};
        boolean threwNonCanon = false;
        try { MiniProtobuf.readVarintField(nonCanonical, 1, 0); }
        catch (IllegalArgumentException ok) { threwNonCanon = true; }
        assert threwNonCanon : "Accepted non-canonical 64-bit varint";

        // 5,000 random round-trip + merge (last-one-wins) + single-pass MasterNetworkInfo checks
        for (int t = 0; t < 5000; t++) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int slot1 = rng.nextInt(4), slot2 = rng.nextInt(4);
            int mtu1 = 1280 + rng.nextInt(300), mtu2 = 1280 + rng.nextInt(300);
            int cid = rng.nextInt(32), proto = rng.nextInt(4);
            String cell1 = "10.0.0." + rng.nextInt(255), cell2 = "10.1.0." + rng.nextInt(255);
            String gw1 = "192.168.49." + (1 + rng.nextInt(250));
            String gw2 = "192.168.50." + (1 + rng.nextInt(250));
            String gw6 = "fe80::" + Integer.toHexString(1 + rng.nextInt(60000));
            String d4 = "223.5.5." + rng.nextInt(255);
            String d6 = "2400:3200::" + (1 + rng.nextInt(99));

            MiniProtobuf.writeVarintField(out, 1, slot1);
            MiniProtobuf.writeStringField(out, 2, cell1);
            MiniProtobuf.writeStringField(out, 2, cell2);
            MiniProtobuf.writeStringField(out, 3, d4);
            MiniProtobuf.writeStringField(out, 3, d6);
            MiniProtobuf.writeStringField(out, 4, "10.0.0.1");
            MiniProtobuf.writeVarintField(out, 5, mtu1);
            MiniProtobuf.writeStringField(out, 6, gw1);
            MiniProtobuf.writeVarintField(out, 7, mtu2);
            MiniProtobuf.writeVarintField(out, 8, cid);
            MiniProtobuf.writeVarintField(out, 9, proto);
            MiniProtobuf.writeStringField(out, 10, gw6);
            MiniProtobuf.writeStringField(out, 11, "unknown-field-skipped");
            // Second scalar occurrences MUST win (protobuf last-one-wins)
            MiniProtobuf.writeVarintField(out, 1, slot2);
            MiniProtobuf.writeStringField(out, 6, gw2);

            byte[] wire = out.toByteArray();
            assert MiniProtobuf.readVarintField(wire, 1, -1) == slot2;
            assert gw2.equals(MiniProtobuf.readStringField(wire, 6));

            MiniProtobuf.MasterNetworkInfo info = MiniProtobuf.parseMasterNetworkInfo(wire);
            assert info.slotId == slot2;
            assert info.cellAddrs.equals(Arrays.asList(cell1, cell2));
            assert info.dnses.equals(Arrays.asList(d4, d6));
            assert info.gateways.equals(Arrays.asList("10.0.0.1"));
            assert info.cellMtu == mtu1;
            assert gw2.equals(info.dataChannelAddr);
            assert info.dataChannelMtu == mtu2;
            assert info.cid == cid && info.protoType == proto;
            assert gw6.equals(info.dataChannelAddrV6);
        }

        // 2,000 random fuzz inputs: must never throw anything except IllegalArgumentException
        for (int t = 0; t < 2000; t++) {
            byte[] fuzz = new byte[rng.nextInt(64)];
            rng.nextBytes(fuzz);
            try {
                MiniProtobuf.parseMasterNetworkInfo(fuzz);
                MiniProtobuf.formatRemoteConfigStatus(fuzz);
            } catch (IllegalArgumentException expected) {}
        }
        System.out.println("PASSED [2/8]: MiniProtobuf properties (5,000 round-trip/merge + 2,000 fuzz + boundary proofs)");
    }

    private static void propVirtualCommProtocol() {
        Random rng = new Random(SEED + 1);

        // Counterexample regression: > 65535 payload must throw, never silently truncate
        byte[] huge = new byte[65536];
        boolean threwDmtp = false, threwDc = false;
        try { VirtualCommProtocol.encodeDmtpFrame((byte)1,(byte)1,(byte)1,(short)0,(short)0,(short)0, huge); }
        catch (IllegalArgumentException ok) { threwDmtp = true; }
        try { VirtualCommProtocol.encodeDcPackage((byte)3,(byte)4,(short)0,(short)0,(short)0,(short)0, huge); }
        catch (IllegalArgumentException ok) { threwDc = true; }
        assert threwDmtp && threwDc;

        // Golden ColorOS wire-layout assertions (prevents any future header/constant drift)
        assert VirtualCommProtocol.DCP_CMD_PUBLISH == 60;
        assert VirtualCommProtocol.DCP_CMD_ACK == 61;
        assert VirtualCommProtocol.DCP_CMD_RESPONSE == 63;
        assert VirtualCommProtocol.TOPIC_DATASHRED == 7;
        byte[] goldenDmtp = VirtualCommProtocol.encodeDmtpFrame(
                (byte) 1, (byte) 1, (byte) 2, (short) 0, (short) 1, (short) -901, new byte[]{0});
        assert goldenDmtp.length == 13 && goldenDmtp[0] == 0x55
                && goldenDmtp[1] == 1 && goldenDmtp[2] == 0
                && goldenDmtp[10] == (byte) (-901 & 0xFF) && goldenDmtp[11] == (byte) ((-901 >>> 8) & 0xFF);
        byte[] goldenAck = VirtualCommProtocol.encodeDcAck((short) 0x0102, (short) 0x0103);
        assert goldenAck.length == 17 && goldenAck[0] == 0x56 && goldenAck[1] == 61
                && goldenAck[11] == 4 && goldenAck[13] == 2 && goldenAck[14] == 1
                && goldenAck[15] == 3 && goldenAck[16] == 1;
        byte[] goldenCap = VirtualCommProtocol.encodeCapability(false, false, true, true, 0);
        assert Arrays.equals(goldenCap, new byte[]{0, 0, 1, 1, 0, 0, 0, 0});

        for (int t = 0; t < 5000; t++) {
            byte topic = (byte) rng.nextInt(), biz = (byte) rng.nextInt(), type = (byte) rng.nextInt();
            short reply = (short) rng.nextInt(), serial = (short) rng.nextInt();
            short msgId = (short) rng.nextInt(); // full 16-bit signed msgId (e.g. -997, -901)
            byte[] payload = new byte[t == 0 ? 0 : (t == 1 ? 65535 : rng.nextInt(256))];
            rng.nextBytes(payload);

            byte[] dmtpWire = VirtualCommProtocol.encodeDmtpFrame(topic, biz, type, reply, serial, msgId, payload);
            VirtualCommProtocol.DmtpFrame df = VirtualCommProtocol.parseDmtpFrame(dmtpWire);
            assert df != null && df.topicId == topic && df.businessId == biz && df.msgType == type
                    && df.reply == reply && df.serial == serial && df.msgId == msgId
                    && Arrays.equals(df.payload, payload);

            short connId = (short) rng.nextInt(), dcMsgId = (short) rng.nextInt(), add = (short) rng.nextInt();
            byte[] dcWire = VirtualCommProtocol.encodeDcPackage(type, topic, connId, serial, dcMsgId, add, payload);
            VirtualCommProtocol.DcPackage dp = VirtualCommProtocol.parseDcPackage(dcWire);
            assert dp != null && dp.cmd == type && dp.topicId == topic && dp.connId == connId
                    && dp.serial == serial && dp.msgId == dcMsgId && dp.additional == add
                    && Arrays.equals(dp.payload, payload);

            boolean c = rng.nextBoolean(), s = rng.nextBoolean(), d = rng.nextBoolean(), sc = rng.nextBoolean();
            int forbid = rng.nextInt();
            VirtualCommProtocol.Capability cap = VirtualCommProtocol.parseCapability(
                    VirtualCommProtocol.encodeCapability(c, s, d, sc, forbid));
            assert cap != null && cap.callShared == c && cap.smsShared == s && cap.dataShared == d
                    && cap.screenOn == sc && cap.forbidFlag == forbid;
        }
        System.out.println("PASSED [3/8]: VirtualCommProtocol properties (5,000 DMTP/DC/Capability round-trips + >65535 guard)");
    }

    private static void propCompatSupportAndPrefs() {
        Random rng = new Random(SEED + 2);

        // Counterexample regressions for Java-C validator parity
        assert !CompatSupport.isValidP2pGateway("10.0.0.1.");
        assert !CompatSupport.isValidP2pGateway("10.0.0.1...");
        assert !CompatSupport.isValidP2pGateway("10.00.01.1");
        assert !CompatSupport.isValidP2pGateway("192.168.199.2");
        assert !CompatSupport.isValidP2pGateway("10.250.0.2");
        assert !CompatSupport.isValidP2pGateway("10.250.1.1");
        assert CompatSupport.isValidP2pGateway("192.168.49.1");
        assert CompatSupport.isValidP2pGateway("172.16.0.1");
        assert CompatSupport.isValidP2pGateway("10.250.0.4");

        assert CompatSupport.isValidP2pGateway6("fe80::1");
        assert CompatSupport.isValidP2pGateway6("fe80::1%p2p-wlan0-0");
        assert !CompatSupport.isValidP2pGateway6("2001:db8::1");
        assert !CompatSupport.isValidP2pGateway6("fd59:7ab9::1");
        assert !CompatSupport.isValidP2pGateway6("::1");

        assert !CompatSupport.isValidP2pIface("p2p-");
        assert CompatSupport.isValidP2pIface("p2p-wlan0-0");
        assert !CompatSupport.isValidP2pIface("p2p-0123456789ab"); // len 16 > 15

        assert !CompatSupport.isValidMac("ZZZZZZZZZZZZZZZZZ");
        assert !CompatSupport.isValidMac("00:00:00:00:00:00");
        assert !CompatSupport.isValidMac("02:00:00:00:00:00");
        assert !CompatSupport.isValidMac("01:11:22:33:44:55"); // multicast
        assert CompatSupport.parseMacBytes("+1:+2:+3:+4:+5:+6") == null;
        assert CompatSupport.parseMacBytes("0001:1:1:1:1:0001") == null;

        // CompatPrefs.parseSwitchFlag NaN / Infinity rejection
        assert CompatPrefs.parseSwitchFlag(Double.NaN) == null;
        assert CompatPrefs.parseSwitchFlag(Double.POSITIVE_INFINITY) == null;
        assert CompatPrefs.parseSwitchFlag("NaN") == null;
        assert CompatPrefs.parseSwitchFlag("Infinity") == null;
        assert Boolean.FALSE.equals(CompatPrefs.parseSwitchFlag("\"0\""));
        assert Boolean.TRUE.equals(CompatPrefs.parseSwitchFlag("\"1\""));

        // 2,000 random hex & MAC round-trips
        for (int t = 0; t < 2000; t++) {
            byte[] raw = new byte[1 + rng.nextInt(64)];
            rng.nextBytes(raw);
            String hex = CompatSupport.toUpperHex(raw);
            assert Arrays.equals(raw, CompatSupport.decodeHex(hex));
            assert hex.equals(CompatSupport.normalizeHex("  " + hex.toLowerCase() + " "));

            byte[] mac = new byte[6];
            rng.nextBytes(mac);
            mac[0] = (byte) (mac[0] & ~1); // unicast
            if ((mac[0] == 0 || mac[0] == 2) && mac[1] == 0 && mac[2] == 0
                    && mac[3] == 0 && mac[4] == 0 && mac[5] == 0) mac[5] = 1;
            String ms = String.format("%02x:%02x:%02x:%02x:%02x:%02x",
                    mac[0]&0xFF, mac[1]&0xFF, mac[2]&0xFF, mac[3]&0xFF, mac[4]&0xFF, mac[5]&0xFF);
            assert CompatSupport.isValidMac(ms);
            assert Arrays.equals(mac, CompatSupport.parseMacBytes(ms));
        }
        System.out.println("PASSED [4/8]: CompatSupport & CompatPrefs properties (Java-C parity, 2,000 hex/MAC round-trips)");
    }

    private static void propBtTapFramingResync() throws IOException {
        Random rng = new Random(SEED + 3);
        for (int t = 0; t < 500; t++) {
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            // Inject adversarial prefix noise (no accidental magic) ending with 't' right before 't', ':'
            int noiseLen = rng.nextInt(16);
            int prev = -1;
            for (int i = 0; i < noiseLen; i++) {
                int b = rng.nextBoolean() ? 't' : rng.nextInt(256);
                if (prev == 't' && b == ':') b = 'x';
                wire.write(b);
                prev = b;
            }
            wire.write('t'); // directly precedes 't', ':' magic!

            // Valid Ethernet + IPv4 frame
            byte[] ip = new byte[20 + rng.nextInt(64)];
            rng.nextBytes(ip);
            ip[0] = 0x45;
            int frameLen = 14 + ip.length;
            wire.write('t');
            wire.write(':');
            wire.write((frameLen >>> 8) & 0xFF);
            wire.write(frameLen & 0xFF);
            // dst mac (6) + src unicast mac (6) + ethType 0x0800 (2)
            wire.write(new byte[]{2,1,2,3,4,5, 2,6,7,8,9,10, 0x08, 0x00});
            wire.write(ip);

            List<byte[]> received = new ArrayList<>();
            BtTapBridge bridge = new BtTapBridge(new ByteArrayOutputStream());
            try {
                bridge.runRxLoop(new ByteArrayInputStream(wire.toByteArray()),
                        (buf, off, len) -> received.add(Arrays.copyOfRange(buf, off, off + len)),
                        () -> true);
            } catch (IOException eof) {
                assert "EOF".equals(eof.getMessage());
            }
            assert received.size() == 1 : "Lost frame after noise on iteration " + t;
            assert Arrays.equals(received.get(0), ip);
        }
        System.out.println("PASSED [5/8]: BtTapBridge stream resync property (500 adversarial 't','t',':' noise streams)");
    }

    interface SampleIface {}
    static final class SampleImpl implements SampleIface {}

    static class SampleTarget {
        static SampleTarget singletonInst() { return new SampleTarget(); }
        public int uniqueSig(String a, long b) { return a.length() + (int) b; }
        public void ambig1(int x) {}
        public void ambig2(int x) {}
        @SuppressWarnings("unused")
        private String secretField = "ok";
        @SuppressWarnings("unused")
        private SampleIface ifaceField = new SampleImpl();
    }

    private static void propHookLookup() throws Exception {
        Method exact = HookLookup.findMethod(SampleTarget.class, "uniqueSig", int.class, String.class, long.class);
        assert "uniqueSig".equals(exact.getName());
        Method fallback = HookLookup.findMethod(SampleTarget.class, "obfuscatedName", int.class, String.class, long.class);
        assert "uniqueSig".equals(fallback.getName());

        boolean threwAmbig = false;
        try { HookLookup.findMethod(SampleTarget.class, "missing", void.class, int.class); }
        catch (NoSuchMethodException ok) { threwAmbig = true; }
        assert threwAmbig;

        Method sg = HookLookup.findSingletonGetter(SampleTarget.class, "renamedGetter");
        assert "singletonInst".equals(sg.getName());

        Field f = HookLookup.findDeclaredField(SampleTarget.class, "renamedField", String.class, false);
        assert "ok".equals(f.get(new SampleTarget()));
        Field ifaceF = HookLookup.findDeclaredField(SampleTarget.class, "ifaceField", SampleIface.class, false);
        assert ifaceF.get(new SampleTarget()) instanceof SampleImpl;
        System.out.println("PASSED [6/8]: HookLookup exact, fallback, ambiguity-rejection & field-access properties");
    }

    private static void propDfsPeerHansKeepAlive() {
        long interval = DfsCompat.PEER_HANS_KEEPALIVE_INTERVAL_MS;
        assert interval > 0L && interval < 5000L : "Keep-alive interval must beat 5s HANS/ANR timeout";
        assert DfsCompat.isPeerWakeTransport(1);  // TRANSPORT_WIFI (P2P)
        assert DfsCompat.isPeerWakeTransport(8);  // TRANSPORT_WIFI_LAN
        assert !DfsCompat.isPeerWakeTransport(2); // TRANSPORT_BT
        assert !DfsCompat.isPeerWakeTransport(4); // TRANSPORT_BLE
        assert !DfsCompat.isPeerWakeTransport(0);
        assert !DfsCompat.isPeerWakeTransport(-1);

        // Exact boundary checks
        assert DfsCompat.computePeerWakeDelayMs(1000L, 1000L, interval) == interval;
        assert DfsCompat.computePeerWakeDelayMs(900L, 1000L, interval) == interval; // clock rewind safe
        assert DfsCompat.computePeerWakeDelayMs(1500L, 1000L, interval) == interval - 500L;
        assert DfsCompat.computePeerWakeDelayMs(1000L + interval - 1L, 1000L, interval) == 1L;
        assert DfsCompat.computePeerWakeDelayMs(1000L + interval, 1000L, interval) == 0L;
        assert DfsCompat.computePeerWakeDelayMs(1000L + interval + 5000L, 1000L, interval) == 0L;
        assert DfsCompat.computePeerWakeDelayMs(1000L, 0L, 0L) == 0L;

        // Randomized discrete-event simulation: real traffic bursts interleaved with idle periods
        // (e.g., streaming Read2 over POSIX pipe) must NEVER have a channel-120 gap > interval,
        // and must NEVER send a wake frame while real channel-120 traffic happened < interval ago.
        Random rng = new Random(SEED ^ 0xDF5017L);
        long now = 10_000L;
        long lastActivity = now;
        long nextWakeCheck = now + interval;
        int wakesSent = 0;
        for (int step = 0; step < 1000; step++) {
            boolean realSendNext = rng.nextInt(5) == 0;
            long nextReal = realSendNext ? now + rng.nextInt((int) (interval * 2)) : Long.MAX_VALUE;
            if (nextReal < nextWakeCheck) {
                now = nextReal;
                assert now - lastActivity <= interval : "Channel-120 gap exceeded interval before real send";
                lastActivity = now;
            } else {
                now = nextWakeCheck;
                long wait = DfsCompat.computePeerWakeDelayMs(now, lastActivity, interval);
                if (wait == 0L) {
                    assert now - lastActivity >= interval : "Wake fired too early during active traffic";
                    assert now - lastActivity <= interval : "Wake fired late";
                    lastActivity = now;
                    nextWakeCheck = now + interval;
                    wakesSent++;
                } else {
                    assert now - lastActivity < interval;
                    nextWakeCheck = now + wait;
                }
            }
        }
        assert wakesSent > 50 : "Expected keep-alive wakes during idle stretches";
        assert DfsCompat.FREECESS_KEEPALIVE_INTERVAL_MS >= 1000L
                && DfsCompat.FREECESS_KEEPALIVE_INTERVAL_MS < 5000L;
        System.out.println("PASSED [7/8]: DfsCompat peer HANS SyncBinder keep-alive invariants ("
                + wakesSent + " wakes verified across 1000 simulated events)");
    }

    private static void propBleScanPowerOptimizer() {
        final int OPP = -1; // ScanSettings.SCAN_MODE_OPPORTUNISTIC
        final int LOW_POWER = 0;
        final int BALANCED = 1;
        final int LOW_LATENCY = 2;
        final int AMBIENT = 3;
        final int CUSTOM = BleScanThrottleGuard.SEM_SCAN_MODE_CUSTOM;

        // 1. Duty-cycle invariants: screen-off <= 0.50% (>10x lower than LOW_POWER 5.13%),
        //    screen-on idle <= 1.15% (>17x lower than BALANCED 19.9%).
        double offDuty = (double) BleScanThrottleGuard.SCREEN_OFF_WINDOW_MS
                / BleScanThrottleGuard.SCREEN_OFF_INTERVAL_MS;
        double idleDuty = (double) BleScanThrottleGuard.SCREEN_ON_IDLE_WINDOW_MS
                / BleScanThrottleGuard.SCREEN_ON_IDLE_INTERVAL_MS;
        assert offDuty > 0.0 && offDuty <= 0.0051 : "Screen-off BLE duty cycle too high: " + offDuty;
        assert idleDuty > 0.0 && idleDuty <= 0.0115 : "Screen-on idle BLE duty cycle too high: " + idleDuty;

        // 2. Exhaustive 5 x 2 x 2 x 2 = 40 state matrix verification
        int[] modes = {OPP, LOW_POWER, BALANCED, LOW_LATENCY, AMBIENT};
        int checked = 0;
        for (int req : modes) {
            for (boolean screenOn : new boolean[]{false, true}) {
                for (boolean connected : new boolean[]{false, true}) {
                    for (boolean burst : new boolean[]{false, true}) {
                        BleScanThrottleGuard.ScanPowerProfile p =
                                BleScanThrottleGuard.computeScanPowerProfile(req, screenOn, connected, burst);
                        checked++;
                        if (req == OPP) {
                            assert p.scanMode == OPP : "OPPORTUNISTIC must remain OPPORTUNISTIC";
                        } else if (req == LOW_LATENCY) {
                            if (burst) {
                                assert p.scanMode == LOW_LATENCY : "Manual LOW_LATENCY burst must be honored";
                            } else if (connected) {
                                assert p.scanMode == OPP : "Post-burst connected LOW_LATENCY must drop to OPP";
                            } else {
                                assert p.isCustom() : "Post-burst disconnected LOW_LATENCY must use CUSTOM";
                            }
                        } else if (connected && !burst) {
                            // Already connected & idle: 0% extra radio duty!
                            assert p.scanMode == OPP : "Connected idle scan must be OPPORTUNISTIC: " + p;
                        } else if (!screenOn) {
                            // Disconnected screen-off: ultra-low 0.50% custom duty with HW APCF filters!
                            assert p.scanMode == CUSTOM
                                    && p.customWindowMs == BleScanThrottleGuard.SCREEN_OFF_WINDOW_MS
                                    && p.customIntervalMs == BleScanThrottleGuard.SCREEN_OFF_INTERVAL_MS
                                    : "Screen-off disconnected scan must use 0.50% CUSTOM: " + p;
                        } else if (burst) {
                            // Screen-on fast discovery burst: honor original mode for instant reconnect!
                            assert p.scanMode == req : "Screen-on burst must preserve requested mode";
                        } else {
                            // Screen-on idle after burst: 1.10% custom duty (18x lower than BALANCED)!
                            assert p.scanMode == CUSTOM
                                    && p.customWindowMs == BleScanThrottleGuard.SCREEN_ON_IDLE_WINDOW_MS
                                    && p.customIntervalMs == BleScanThrottleGuard.SCREEN_ON_IDLE_INTERVAL_MS
                                    : "Screen-on idle scan must use 1.10% CUSTOM: " + p;
                        }
                    }
                }
            }
        }
        assert checked == 40;
        System.out.println("PROVED [8/8]: BleScanThrottleGuard adaptive power policy exhaustive matrix ("
                + checked + " states, off=" + String.format("%.2f%%", offDuty * 100.0)
                + ", idle=" + String.format("%.2f%%", idleDuty * 100.0) + ", connected=0.00%)");
    }
}

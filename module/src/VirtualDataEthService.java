package local.tabs9.opluscompat;

import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.text.TextUtils;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Bound + started service managing the native Ethernet (eth9) Communication Sharing session
 * through the KernelSU tabs9_p2p_bridge daemon. VirtualCommBridge inside com.oplus.padconnect
 * binds this service with BIND_AUTO_CREATE while sharing is enabled so it runs silently without
 * any persistent notification or periodic speed-meter wakeups.
 */
public final class VirtualDataEthService extends Service {
    private static final String TAG = "TabS9VDataEth";
    static final String ACTION_START = "local.tabs9.opluscompat.ACTION_VDATA_START";
    static final String ACTION_STOP = "local.tabs9.opluscompat.ACTION_VDATA_STOP";
    static final String ACTION_SET_P2P_GW = "local.tabs9.opluscompat.ACTION_VDATA_P2P_GW";
    static final String ACTION_BRIDGE_FAILED = "local.tabs9.opluscompat.ACTION_BRIDGE_FAILED";
    static final String EXTRA_REQUEST_ID = "bridge_request_id";
    static final String EXTRA_BT_ADDR = "bt_addr";
    static final String EXTRA_DNS = "dns_list";
    static final String EXTRA_MTU = "mtu";
    static final String EXTRA_P2P_GW = "p2p_gw";
    static final String EXTRA_P2P_IFACE = "p2p_iface";
    static final String EXTRA_P2P_GW6 = "p2p_gw6";

    private static final UUID BT_NET_UUID = UUID.fromString("3DFE74AD-B327-C50D-C9D4-39D158639FD2");
    private static final int DEFAULT_MTU = 1400;
    private static final int P2P_BRIDGE_PORT = 19949;

    private static final int ETH_MSG_BT_PKT = 0x01;
    private static final int ETH_MSG_SET_P2P = 0x02;
    private static final int ETH_MSG_CLEAR_P2P = 0x03;
    private static final byte[] DEFAULT_DNS1 = new byte[]{(byte) 223, 5, 5, 5};
    private static final byte[] DEFAULT_DNS2 = new byte[]{(byte) 223, 6, 6, 6};

    private static final long[] RETRY_BACKOFF_MS = {1500L, 3000L, 6000L, 12000L, 20000L};

    private interface PacketSink {
        void writeIpv4(byte[] packet, int len) throws IOException;
    }

    private static final class P2pTarget {
        final String gw, iface, gw6, peer, id;
        final boolean useIpv6;

        P2pTarget(String gw, String iface, String gw6, String peer, String id, boolean allowIpv6) {
            this.gw = gw;
            this.iface = iface;
            this.gw6 = gw6;
            this.peer = peer;
            this.id = id;
            this.useIpv6 = allowIpv6 && !gw6.isEmpty();
        }

        P2pTarget withIpv6Policy(boolean allow) {
            return useIpv6 == (allow && !gw6.isEmpty()) ? this
                    : new P2pTarget(gw, iface, gw6, peer, id, allow);
        }
    }

    private static final class DaemonAttempt {
        FileDescriptor cancelWakeFd;
        volatile boolean cancelled;
        LocalSocket socket;
        final GatewayCommands<P2pTarget> commands = new GatewayCommands<>();
    }

    private static final class EthSession {
        final String peer;
        final byte[][] dns4;
        final byte[] dns6;
        final int mtu;
        final Object writeLock = new Object();
        volatile PacketSink btSink;
        volatile boolean ready;
        volatile OutputStream out;
        DaemonAttempt attempt;
        P2pTarget p2pTarget;
        BluetoothSocket bluetooth;
        Thread ethThread;
        Thread btThread;

        EthSession(String peer, String[] dns, int mtu) {
            this.peer = peer;
            dns4 = resolveDnsPair(dns);
            dns6 = resolveDns6(dns);
            this.mtu = mtu;
        }
    }

    private final IBinder localBinder = new Binder();
    private final SecureRandom secureRandom = new SecureRandom();
    private final ExecutorService ctlExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "TabS9-VData-EthCtl");
        t.setDaemon(true);
        return t;
    });

    private static volatile boolean sRunning;
    private volatile boolean p2pHighSpeedActive;
    private volatile EthSession session;
    private volatile long lastWakeNudgeElapsed;
    private boolean screenWakeReceiverRegistered;
    private final BroadcastReceiver screenWakeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (session != null && !p2pHighSpeedActive) {
                nudgePadConnectScreenWake(2000L, intent != null ? intent.getAction() : "screen");
            }
        }
    };
    private P2pTarget pendingP2p;
    private boolean allowIpv6;
    private final ContentObserver ipv6Observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) {
            refreshIpv6Policy();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        getContentResolver().registerContentObserver(CompatPrefs.SETTINGS_URI.buildUpon()
                .appendPath("global").appendPath(CompatPrefs.KEY_SHARE_IPV6).build(), false, ipv6Observer);
        refreshIpv6Policy();
    }

    private synchronized void refreshIpv6Policy() {
        allowIpv6 = CompatSupport.getGlobalBoolean(this, CompatPrefs.KEY_SHARE_IPV6, true);
        if (pendingP2p != null) pendingP2p = pendingP2p.withIpv6Policy(allowIpv6);
        EthSession current = session;
        if (current != null && current.p2pTarget != null) {
            current.p2pTarget = current.p2pTarget.withIpv6Policy(allowIpv6);
            dispatchP2pCommand(current);
        }
    }

    static boolean isServiceRunning() {
        return sRunning;
    }

    static void startEthService(Context context, String btAddr, String[] dnsList, int mtu) {
        Intent svc = new Intent(context, VirtualDataEthService.class);
        svc.setAction(ACTION_START);
        svc.putExtra(EXTRA_BT_ADDR, btAddr);
        svc.putExtra(EXTRA_DNS, dnsList);
        svc.putExtra(EXTRA_MTU, mtu);
        try {
            context.startService(svc);
        } catch (Throwable error) {
            Log.w(TAG, "Could not start VirtualDataEthService", error);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        Log.i(TAG, "VirtualDataEthService bound by client");
        return localBinder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.i(TAG, "VirtualDataEthService unbound by client");
        return false;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            Log.i(TAG, "Stopping VirtualDataEthService");
            stopSession();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_SET_P2P_GW.equals(intent.getAction())) {
            applyP2pGateway(
                    intent.getStringExtra(EXTRA_P2P_GW),
                    intent.getStringExtra(EXTRA_P2P_IFACE),
                    intent.getStringExtra(EXTRA_P2P_GW6),
                    intent.getStringExtra(EXTRA_BT_ADDR),
                    intent.getStringExtra(EXTRA_REQUEST_ID));
            return START_NOT_STICKY;
        }

        String btAddr = intent.getStringExtra(EXTRA_BT_ADDR);
        String[] dnsList = intent.getStringArrayExtra(EXTRA_DNS);
        int mtu = intent.getIntExtra(EXTRA_MTU, DEFAULT_MTU);
        if (mtu < 1280 || mtu > DEFAULT_MTU) mtu = DEFAULT_MTU;
        if (TextUtils.isEmpty(btAddr)) {
            Log.w(TAG, "START missing bt_addr");
            stopSelf();
            return START_NOT_STICKY;
        }
        startSession(btAddr, dnsList, mtu);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "VirtualDataEthService.onDestroy");
        getContentResolver().unregisterContentObserver(ipv6Observer);
        stopSession();
        CommShareTileService.notifyServiceStateChanged(this);
        ctlExecutor.shutdownNow();
        super.onDestroy();
    }

    private synchronized void startSession(String btAddr, String[] dnsList, int mtu) {
        EthSession previous = session;
        EthSession current = new EthSession(btAddr, dnsList, mtu);
        boolean samePeer = previous != null && previous.peer.equalsIgnoreCase(btAddr);
        if (samePeer && previous.mtu == mtu && Arrays.deepEquals(previous.dns4, current.dns4)
                && Arrays.equals(previous.dns6, current.dns6)) return;
        P2pTarget requested = pendingP2p;
        if (samePeer) current.p2pTarget = previous.p2pTarget;
        stopSession();
        if (requested != null && current.peer.equalsIgnoreCase(requested.peer)) {
            current.p2pTarget = requested;
        } else {
            pendingP2p = requested;
        }
        session = current;
        sRunning = true;
        registerScreenWakeReceiver();
        publishTransportStateFile();
        current.ethThread = new Thread(() -> runEthSessionLoop(current), "TabS9-VData-Eth");
        current.btThread = new Thread(() -> runBluetoothLoop(current), "TabS9-VData-BT");
        current.ethThread.start();
        current.btThread.start();
        Log.i(TAG, "Started native Ethernet (eth9) session peer=" + btAddr + " mtu=" + current.mtu);
    }

    private synchronized void stopSession() {
        EthSession previous = session;
        session = null;
        pendingP2p = null;
        sRunning = false;
        p2pHighSpeedActive = false;
        unregisterScreenWakeReceiver();
        publishTransportStateFile();
        if (previous == null) return;
        previous.ready = false;
        previous.out = null;
        previous.btSink = null;
        previous.p2pTarget = null;
        DaemonAttempt attempt = previous.attempt;
        previous.attempt = null;
        if (attempt != null) {
            attempt.cancelled = true;
            wakeCancelPipe(attempt.cancelWakeFd);
            closeSocketQuietly(attempt.socket);
        }
        CompatSupport.closeQuietly(previous.bluetooth);
        if (previous.ethThread != null) previous.ethThread.interrupt();
        if (previous.btThread != null) previous.btThread.interrupt();
        notifyAll();
    }

    private synchronized void applyP2pGateway(String gw, String iface, String gw6, String peer, String id) {
        boolean enable = CompatSupport.isValidP2pGateway(gw) && CompatSupport.isValidP2pIface(iface)
                && !TextUtils.isEmpty(peer) && !TextUtils.isEmpty(id);
        String cleanGw6 = CompatSupport.isValidP2pGateway6(gw6) ? CompatSupport.stripIpv6Zone(gw6) : "";
        EthSession current = session;
        P2pTarget next = enable ? new P2pTarget(gw.trim(), iface.trim(), cleanGw6, peer, id, allowIpv6) : null;
        if (next == null && (TextUtils.isEmpty(id) || TextUtils.isEmpty(peer))) return;
        if (current == null || !current.peer.equalsIgnoreCase(peer)) {
            if (next == null && (pendingP2p == null || !pendingP2p.id.equals(id))) return;
            pendingP2p = next;
            return;
        }
        if (next == null && (current.p2pTarget == null || !id.equals(current.p2pTarget.id))) return;
        if (current.p2pTarget != null && next != null && next.id.equals(current.p2pTarget.id)) return;

        current.p2pTarget = next;
        dispatchP2pCommand(current);
    }

    // Called under the service lock. Every command, including initial setup, goes through here.
    private void dispatchP2pCommand(EthSession current) {
        DaemonAttempt attempt = current.attempt;
        P2pTarget target = current.p2pTarget;
        if (!current.ready || attempt == null || !attempt.commands.begin(target)) return;
        OutputStream out = current.out;
        ctlExecutor.execute(() -> {
            try {
                byte[] payload = target == null ? null : encodeP2pPayload(target.gw, target.iface,
                        target.useIpv6 ? target.gw6 : "");
                synchronized (current.writeLock) {
                    if (out != current.out || !current.ready) return;
                    writeFrame(out, target == null ? ETH_MSG_CLEAR_P2P : ETH_MSG_SET_P2P,
                            payload, 0, payload == null ? 0 : payload.length);
                }
            } catch (IOException error) {
                Log.w(TAG, "Gateway write failed; reconnecting daemon socket", error);
                closeSocketQuietly(attempt.socket);
            }
        });
    }

    private void runEthSessionLoop(EthSession current) {
        int failures = 0;
        while (session == current) {
            DaemonAttempt attempt = new DaemonAttempt();
            LocalSocket sock = null;
            try {
                synchronized (this) {
                    if (session != current) return;
                    current.attempt = attempt;
                }
                sock = acceptDaemon(current, attempt);
                synchronized (this) {
                    if (attempt.cancelled || session != current) return;
                    attempt.socket = sock;
                }
                sock.setSoTimeout(5000);
                OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 65536);
                DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 65536));

                byte[][] dnsPair = current.dns4;
                byte[] dns6 = current.dns6;
                byte[] handshake = new byte[32];
                handshake[0] = 'E';
                handshake[1] = 'T';
                handshake[2] = 'H';
                handshake[3] = '2';
                handshake[4] = (byte) ((current.mtu >>> 8) & 0xFF);
                handshake[5] = (byte) (current.mtu & 0xFF);
                System.arraycopy(dnsPair[0], 0, handshake, 8, 4);
                System.arraycopy(dnsPair[1], 0, handshake, 12, 4);
                if (dns6 != null) {
                    System.arraycopy(dns6, 0, handshake, 16, 16);
                }
                out.write(handshake);
                out.flush();

                if (in.read() != 1) {
                    throw new IOException("KernelSU eth9 setup rejected");
                }
                sock.setSoTimeout(0);

                synchronized (this) {
                    if (attempt.cancelled || session != current) return;
                    current.out = out;
                    current.ready = true;
                    failures = 0;
                    publishTransportStateFile();
                    dispatchP2pCommand(current);
                    notifyAll();
                }
                Log.i(TAG, "Native Ethernet (eth9) active mtu=" + current.mtu);

                byte[] packet = new byte[4096];
                while (session == current && current.ready) {
                    int type = in.readUnsignedByte();
                    int len = in.readUnsignedShort();
                    if (len > packet.length) {
                        throw new IOException("Invalid ETH frame length=" + len);
                    }
                    if (len > 0) {
                        in.readFully(packet, 0, len);
                    }
                    if (session != current) break;

                    if (type == ETH_MSG_BT_PKT) {
                        if (!p2pHighSpeedActive) {
                            maybeNudgeOnInteractiveBtTraffic();
                        }
                        if (len >= 20 && (packet[0] & 0xF0) == 0x40) {
                            PacketSink sink = current.btSink;
                            if (sink != null) {
                                try {
                                    sink.writeIpv4(packet, len);
                                } catch (IOException error) {
                                    synchronized (this) {
                                        if (current.btSink == sink) {
                                            current.btSink = null;
                                            publishTransportStateFile();
                                            CompatSupport.closeQuietly(current.bluetooth);
                                        }
                                    }
                                }
                            }
                        }
                    } else if (type == ETH_MSG_SET_P2P && len == 1) {
                        boolean active = (packet[0] & 0xFF) == 1;
                        String failedId = null;
                        synchronized (this) {
                            if (session != current) break;
                            if (!attempt.commands.awaitingReply()) {
                                throw new IOException("Unexpected gateway reply");
                            }
                            P2pTarget completed = attempt.commands.acknowledge(active);
                            p2pHighSpeedActive = active && completed != null;
                            if (p2pHighSpeedActive) {
                                Log.i(TAG, "P2P gateway applied, IPv6 gateway requested=" + completed.useIpv6);
                                current.btSink = null;
                                CompatSupport.closeQuietly(current.bluetooth);
                                current.bluetooth = null;
                            } else if (completed != null && completed == current.p2pTarget) {
                                failedId = completed.id;
                                current.p2pTarget = null;
                            }
                            publishTransportStateFile();
                            dispatchP2pCommand(current);
                            notifyAll();
                        }
                        if (failedId != null) {
                            sendBridgeFailedBroadcast(failedId);
                        }
                    }
                }
            } catch (IOException | RuntimeException error) {
                if (session == current) {
                    Log.w(TAG, "Native Ethernet (eth9) session ended: " + error.getMessage());
                }
            } finally {
                synchronized (this) {
                    current.ready = false;
                    current.out = null;
                    if (current.attempt == attempt) {
                        current.attempt = null;
                    }
                    if (session == current) {
                        p2pHighSpeedActive = false;
                        current.btSink = null;
                        CompatSupport.closeQuietly(current.bluetooth);
                        current.bluetooth = null;
                        publishTransportStateFile();
                        notifyAll();
                    }
                }
                closeSocketQuietly(sock);
            }

            if (session != current) return;
            synchronized (this) {
                if (session != current) return;
                try {
                    wait(RETRY_BACKOFF_MS[failures]);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                }
                failures = Math.min(failures + 1, RETRY_BACKOFF_MS.length - 1);
            }
        }
    }

    private void runBluetoothLoop(EthSession current) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !BluetoothAdapter.checkBluetoothAddress(current.peer)) return;
        BluetoothDevice device = adapter.getRemoteDevice(current.peer);
        BtTapBridge.Ipv4Consumer rxSink = (buf, off, len) ->
                sendEthFrame(current, ETH_MSG_BT_PKT, buf, off, len);
        int failures = 0;
        try {
            while (session == current) {
                BluetoothSocket sock = null;
                PacketSink sink = null;
                try {
                    synchronized (this) {
                        while (session == current && (p2pHighSpeedActive || !current.ready)) {
                            wait();
                        }
                        if (session != current) return;
                        sock = device.createInsecureRfcommSocketToServiceRecord(BT_NET_UUID);
                        current.bluetooth = sock;
                    }
                    sock.connect();
                    InputStream btIn = new BufferedInputStream(sock.getInputStream(), 32768);
                    BtTapBridge tap = new BtTapBridge(new BufferedOutputStream(sock.getOutputStream(), 32768));
                    tap.sendInitialArpRequest();
                    sink = tap::sendIpv4Packet;
                    synchronized (this) {
                        if (session != current || !current.ready || p2pHighSpeedActive || current.bluetooth != sock) continue;
                        current.btSink = sink;
                        failures = 0;
                        publishTransportStateFile();
                    }
                    final PacketSink published = sink;
                    tap.runRxLoop(btIn, rxSink, () -> session == current && current.btSink == published);
                } catch (IOException | SecurityException error) {
                    if (session == current && !p2pHighSpeedActive) {
                        Log.w(TAG, "Bluetooth transport ended: " + error.getMessage());
                    }
                } finally {
                    synchronized (this) {
                        if (sink != null && current.btSink == sink) {
                            current.btSink = null;
                            publishTransportStateFile();
                        }
                        if (current.bluetooth == sock) current.bluetooth = null;
                    }
                    CompatSupport.closeQuietly(sock);
                }
                synchronized (this) {
                    if (session == current && !p2pHighSpeedActive) {
                        wait(RETRY_BACKOFF_MS[failures]);
                        failures = Math.min(failures + 1, RETRY_BACKOFF_MS.length - 1);
                    }
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private LocalSocket acceptDaemon(EthSession current, DaemonAttempt attempt) throws IOException {
        byte[] id = new byte[16];
        secureRandom.nextBytes(id);
        String name = "tabs9.vdata." + CompatSupport.toHex(id, false, 0);
        FileDescriptor[] cancelPipe = null;
        try (LocalServerSocket listener = new LocalServerSocket(name);
             DatagramSocket wake = new DatagramSocket()) {
            cancelPipe = Os.pipe();
            synchronized (this) {
                if (attempt.cancelled || session != current) {
                    throw new IOException("Bridge attempt cancelled");
                }
                attempt.cancelWakeFd = cancelPipe[1];
            }
            InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
            wake.send(new DatagramPacket(id, id.length, loopback, P2P_BRIDGE_PORT));
            StructPollfd listenPoll = new StructPollfd();
            listenPoll.fd = listener.getFileDescriptor();
            listenPoll.events = (short) OsConstants.POLLIN;
            StructPollfd cancelPoll = new StructPollfd();
            cancelPoll.fd = cancelPipe[0];
            cancelPoll.events = (short) OsConstants.POLLIN;
            StructPollfd[] polls = new StructPollfd[]{listenPoll, cancelPoll};
            long deadline = SystemClock.elapsedRealtime() + 3000;
            int left;
            while (!attempt.cancelled && (left = (int) (deadline - SystemClock.elapsedRealtime())) > 0) {
                if (Os.poll(polls, left) == 0) break;
                if (attempt.cancelled || (cancelPoll.revents & OsConstants.POLLIN) != 0) break;
                if ((listenPoll.revents & OsConstants.POLLIN) == 0) continue;
                LocalSocket candidate = listener.accept();
                try {
                    if (candidate.getPeerCredentials().getUid() == 0) return candidate;
                } catch (IOException error) {
                    candidate.close();
                    throw error;
                }
                candidate.close();
            }
            throw new IOException(attempt.cancelled
                    ? "Bridge attempt cancelled" : "Timed out awaiting KernelSU bridge");
        } catch (ErrnoException error) {
            throw new IOException("Unable to wait for KernelSU bridge", error);
        } finally {
            synchronized (this) {
                attempt.cancelWakeFd = null;
            }
            if (cancelPipe != null) {
                closeFdQuietly(cancelPipe[0]);
                closeFdQuietly(cancelPipe[1]);
            }
        }
    }

    private void sendEthFrame(EthSession current, int type, byte[] data, int off, int len) throws IOException {
        synchronized (current.writeLock) {
            OutputStream out = current.out;
            if (out == null || !current.ready || session != current) {
                throw new IOException("ETH bridge not ready");
            }
            writeFrame(out, type, data, off, len);
        }
    }

    private static void writeFrame(OutputStream out, int type, byte[] data, int off, int len)
            throws IOException {
        out.write(type);
        out.write(len >>> 8);
        out.write(len);
        if (len > 0) out.write(data, off, len);
        out.flush();
    }

    private synchronized String transportState() {
        if (session == null) return "off";
        if (!session.ready) return "unavailable";
        if (p2pHighSpeedActive) return "p2p";
        return session.btSink == null ? "connecting" : "bluetooth";
    }

    /** Persists 1-word transport state so KernelSU WebUI reads it in <1ms without dumpsys Binder IPC. */
    private void publishTransportStateFile() {
        String state = transportState();
        try {
            java.io.File dir = getFilesDir();
            if (dir == null) return;
            java.io.File tmp = new java.io.File(dir, "transport_state.tmp");
            java.io.File dst = new java.io.File(dir, "transport_state");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                fos.write(state.getBytes(StandardCharsets.US_ASCII));
            }
            if (!tmp.renameTo(dst)) tmp.delete();
        } catch (Throwable ignored) {}
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter writer, String[] args) {
        writer.println("TABS9_TRANSPORT=" + transportState());
    }

    private void sendBridgeFailedBroadcast(String requestId) {
        if (TextUtils.isEmpty(requestId)) return;
        Intent failure = new Intent(ACTION_BRIDGE_FAILED)
                .setPackage("com.oplus.padconnect")
                .putExtra(EXTRA_REQUEST_ID, requestId);
        sendBroadcast(failure);
    }

    private static byte[] encodeP2pPayload(String gw, String iface, String gw6) throws IOException {
        byte[] gwBytes = gw.getBytes(StandardCharsets.US_ASCII);
        byte[] ifaceBytes = iface.getBytes(StandardCharsets.US_ASCII);
        if (gwBytes.length >= 16 || ifaceBytes.length >= 16) {
            throw new IOException("Invalid P2P bridge parameters");
        }
        if (!TextUtils.isEmpty(gw6)) {
            byte[] gw6Bytes = gw6.getBytes(StandardCharsets.US_ASCII);
            if (gw6Bytes.length < 48) {
                byte[] request = new byte[80];
                System.arraycopy(gwBytes, 0, request, 0, gwBytes.length);
                System.arraycopy(ifaceBytes, 0, request, 16, ifaceBytes.length);
                System.arraycopy(gw6Bytes, 0, request, 32, gw6Bytes.length);
                return request;
            }
        }
        byte[] request = new byte[32];
        System.arraycopy(gwBytes, 0, request, 0, gwBytes.length);
        System.arraycopy(ifaceBytes, 0, request, 16, ifaceBytes.length);
        return request;
    }

    private static byte[][] resolveDnsPair(String[] dnsList) {
        byte[] dns1 = DEFAULT_DNS1.clone();
        byte[] dns2 = DEFAULT_DNS2.clone();
        if (dnsList != null) {
            for (String raw : dnsList) {
                byte[] ip = parsePublicIpv4(raw);
                if (ip != null && !Arrays.equals(ip, dns1)) {
                    dns2 = ip;
                    break;
                }
            }
        }
        return new byte[][]{dns1, dns2};
    }

    private static byte[] resolveDns6(String[] dnsList) {
        if (dnsList == null) return null;
        for (String raw : dnsList) {
            byte[] ip = parsePublicIpv6(raw);
            if (ip != null) return ip;
        }
        return null;
    }

    private static byte[] parsePublicIpv6(String raw) {
        String clean = CompatSupport.stripIpv6Zone(raw);
        if (clean.isEmpty() || !clean.contains(":")) return null;
        try {
            InetAddress addr = android.net.InetAddresses.parseNumericAddress(clean);
            if (!(addr instanceof Inet6Address)) return null;
            if (addr.isAnyLocalAddress() || addr.isLoopbackAddress()
                    || addr.isLinkLocalAddress() || addr.isMulticastAddress()
                    || addr.isSiteLocalAddress()) {
                return null;
            }
            byte[] b = addr.getAddress();
            if ((b[0] & 0xFE) == 0xFC) return null; // ULA fc00::/7
            return b;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] parsePublicIpv4(String raw) {
        if (TextUtils.isEmpty(raw)) return null;
        String trimmed = raw.trim();
        if (!trimmed.contains(".") || trimmed.contains(":")) return null;
        try {
            InetAddress addr = android.net.InetAddresses.parseNumericAddress(trimmed);
            if (!(addr instanceof Inet4Address)) return null;
            byte[] b = addr.getAddress();
            int o0 = b[0] & 0xFF;
            if (o0 == 0 || o0 == 127 || o0 >= 224) return null;
            return b;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void wakeCancelPipe(FileDescriptor fd) {
        if (fd == null) return;
        try {
            Os.write(fd, new byte[]{1}, 0, 1);
        } catch (ErrnoException | IOException ignored) {}
    }

    private static void closeFdQuietly(FileDescriptor fd) {
        if (fd == null) return;
        try {
            Os.close(fd);
        } catch (ErrnoException ignored) {}
    }

    private void registerScreenWakeReceiver() {
        if (screenWakeReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(screenWakeReceiver, filter, Context.RECEIVER_EXPORTED);
            screenWakeReceiverRegistered = true;
        } catch (Throwable error) {
            Log.w(TAG, "Could not register screen-wake receiver", error);
        }
    }

    private void unregisterScreenWakeReceiver() {
        if (!screenWakeReceiverRegistered) return;
        screenWakeReceiverRegistered = false;
        try {
            unregisterReceiver(screenWakeReceiver);
        } catch (Throwable ignored) {}
    }

    private void maybeNudgeOnInteractiveBtTraffic() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastWakeNudgeElapsed < 10000L) return;
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null && pm.isInteractive()) {
                nudgePadConnectScreenWake(10000L, "bt-traffic");
            }
        } catch (Throwable ignored) {}
    }

    private void nudgePadConnectScreenWake(long minIntervalMs, String reason) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastWakeNudgeElapsed < minIntervalMs) return;
        lastWakeNudgeElapsed = now;
        Log.i(TAG, "Interactive while on BT channel (" + reason + "); waking PadConnect to restore Wi-Fi P2P");
        CommShareTileService.sendBridgeSyncRequest(this);
    }

    private static void closeSocketQuietly(LocalSocket socket) {
        if (socket == null) return;
        try { socket.shutdownInput(); } catch (IOException ignored) {}
        try { socket.shutdownOutput(); } catch (IOException ignored) {}
        CompatSupport.closeQuietly(socket);
    }
}

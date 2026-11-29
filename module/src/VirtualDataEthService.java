package local.tabs9.opluscompat;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Binder;
import android.os.IBinder;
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
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bound + started service managing the native Ethernet (eth9) Communication Sharing session
 * through the KernelSU tabs9_p2p_bridge daemon. Because VirtualCommBridge inside
 * com.oplus.padconnect binds this service with BIND_AUTO_CREATE while sharing is enabled,
 * Android 15 ActivityManager will never stop it for app-idle even when notifications are muted.
 */
public final class VirtualDataEthService extends Service {
    private static final String TAG = "TabS9VDataEth";
    static final String ACTION_START = "local.tabs9.opluscompat.ACTION_VDATA_START";
    static final String ACTION_STOP = "local.tabs9.opluscompat.ACTION_VDATA_STOP";
    static final String ACTION_SET_P2P_GW = "local.tabs9.opluscompat.ACTION_VDATA_P2P_GW";
    static final String ACTION_REFRESH_NOTIF = "local.tabs9.opluscompat.ACTION_VDATA_REFRESH_NOTIF";
    static final String ACTION_BRIDGE_FAILED = "local.tabs9.opluscompat.ACTION_BRIDGE_FAILED";
    static final String EXTRA_REQUEST_ID = "bridge_request_id";
    static final String EXTRA_BT_ADDR = "bt_addr";
    static final String EXTRA_DNS = "dns_list";
    static final String EXTRA_MTU = "mtu";
    static final String EXTRA_P2P_GW = "p2p_gw";
    static final String EXTRA_P2P_IFACE = "p2p_iface";
    static final String EXTRA_STARTED_FOREGROUND = "started_foreground";

    private static final UUID BT_NET_UUID = UUID.fromString("3DFE74AD-B327-C50D-C9D4-39D158639FD2");
    private static final int DEFAULT_MTU = 1400;
    private static final int P2P_BRIDGE_PORT = 19949;
    private static final String CHANNEL_ID = "tabs9_vdata_vpn";
    private static final int NOTIFY_ID = 0x564454;

    private static final int ETH_MSG_BT_PKT = 0x01;
    private static final int ETH_MSG_SET_P2P = 0x02;
    private static final int ETH_MSG_CLEAR_P2P = 0x03;
    private static final int ETH_MSG_STATS = 0x04;
    private static final byte[] DEFAULT_DNS1 = new byte[]{(byte) 223, 5, 5, 5};
    private static final byte[] DEFAULT_DNS2 = new byte[]{(byte) 223, 6, 6, 6};

    private static final long[] RETRY_BACKOFF_MS = {1500L, 3000L, 6000L, 12000L, 20000L};
    private static final long SPEED_TICK_ACTIVE_MS = 2000L;
    private static final long SPEED_TICK_IDLE_MS = 5000L;

    // "\u901a\u4fe1\u5171\u4eab\u7f51\u7edc" = Communication Sharing Network
    private static final String LABEL_TITLE = "\u901a\u4fe1\u5171\u4eab\u7f51\u7edc";
    // "\u6b63\u5728\u901a\u8fc7\u84dd\u7259\u4f7f\u7528\u624b\u673a\u79fb\u52a8\u7f51\u7edc"
    private static final String LABEL_RUNNING_BT = "\u6b63\u5728\u901a\u8fc7\u84dd\u7259\u4f7f\u7528\u624b\u673a\u79fb\u52a8\u7f51\u7edc";
    // "\u6b63\u5728\u901a\u8fc7\u9ad8\u901f Wi-Fi P2P \u4f7f\u7528\u624b\u673a 5G \u7f51\u7edc"
    private static final String LABEL_RUNNING_P2P = "\u6b63\u5728\u901a\u8fc7\u9ad8\u901f Wi-Fi P2P \u4f7f\u7528\u624b\u673a 5G \u7f51\u7edc";

    private interface PacketSink {
        void writeIpv4(byte[] packet, int len) throws IOException;
    }

    private static final class P2pTarget {
        final String gw, iface, peer, id;

        P2pTarget(String gw, String iface, String peer, String id) {
            this.gw = gw;
            this.iface = iface;
            this.peer = peer;
            this.id = id;
        }
    }

    private static final class DaemonAttempt {
        FileDescriptor cancelWakeFd;
        volatile boolean cancelled;
        LocalSocket socket;
    }

    private static final class EthSession {
        final String peer;
        final String[] dns;
        final int mtu;
        final Object writeLock = new Object();
        volatile PacketSink btSink;
        volatile boolean ready;
        volatile OutputStream out;
        DaemonAttempt attempt;
        P2pTarget p2pTarget;
        String pendingP2pId;
        BluetoothSocket bluetooth;
        Thread ethThread;
        Thread btThread;

        EthSession(String peer, String[] dns, int mtu) {
            this.peer = peer;
            this.dns = dns;
            this.mtu = mtu;
        }
    }

    private final IBinder localBinder = new Binder();
    private final Object notifLock = new Object();
    private final SecureRandom secureRandom = new SecureRandom();
    private final AtomicLong totalRxBytes = new AtomicLong();
    private final AtomicLong totalTxBytes = new AtomicLong();
    private final AtomicBoolean channelCreated = new AtomicBoolean();
    private final ExecutorService ctlExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "TabS9-VData-EthCtl");
        t.setDaemon(true);
        return t;
    });

    private static volatile boolean sRunning;
    private volatile boolean running;
    private volatile boolean notifEnabled = true;
    private volatile boolean foregroundActive;
    private volatile boolean p2pHighSpeedActive;
    private volatile EthSession session;
    private P2pTarget pendingP2p;
    private volatile Thread speedThread;

    static boolean isServiceRunning() {
        return sRunning;
    }

    static void startEthService(Context context, String btAddr, String[] dnsList, int mtu) {
        Intent svc = new Intent(context, VirtualDataEthService.class);
        svc.setAction(ACTION_START);
        svc.putExtra(EXTRA_BT_ADDR, btAddr);
        svc.putExtra(EXTRA_DNS, dnsList);
        svc.putExtra(EXTRA_MTU, mtu);
        if (CompatPrefs.isDataNotificationEnabled(context)) {
            svc.putExtra(EXTRA_STARTED_FOREGROUND, true);
            try {
                context.startForegroundService(svc);
            } catch (Throwable error) {
                Log.w(TAG, "Could not start foreground VirtualDataEthService", error);
            }
        } else {
            svc.putExtra(EXTRA_STARTED_FOREGROUND, false);
            try {
                context.startService(svc);
            } catch (Throwable error) {
                svc.putExtra(EXTRA_STARTED_FOREGROUND, true);
                try {
                    context.startForegroundService(svc);
                } catch (Throwable fallbackError) {
                    Log.w(TAG, "Could not start silent VirtualDataEthService", fallbackError);
                }
            }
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
            hideForegroundNotification();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_SET_P2P_GW.equals(intent.getAction())) {
            applyP2pGateway(
                    intent.getStringExtra(EXTRA_P2P_GW),
                    intent.getStringExtra(EXTRA_P2P_IFACE),
                    intent.getStringExtra(EXTRA_BT_ADDR),
                    intent.getStringExtra(EXTRA_REQUEST_ID));
            return START_NOT_STICKY;
        }
        if (ACTION_REFRESH_NOTIF.equals(intent.getAction())) {
            if (!running) {
                stopSelf();
                return START_NOT_STICKY;
            }
            notifEnabled = CompatPrefs.isDataNotificationEnabled(this);
            if (notifEnabled) {
                showOrUpdateNotification(p2pHighSpeedActive ? LABEL_RUNNING_P2P : LABEL_RUNNING_BT, true);
                ensureSpeedMeterStarted();
            } else {
                stopSpeedMeter();
                hideForegroundNotification();
            }
            return START_NOT_STICKY;
        }

        String btAddr = intent.getStringExtra(EXTRA_BT_ADDR);
        String[] dnsList = intent.getStringArrayExtra(EXTRA_DNS);
        int mtu = intent.getIntExtra(EXTRA_MTU, DEFAULT_MTU);
        if (mtu < 1200 || mtu > DEFAULT_MTU) mtu = DEFAULT_MTU;
        boolean startedFgs = intent.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false);
        if (TextUtils.isEmpty(btAddr)) {
            Log.w(TAG, "START missing bt_addr");
            if (startedFgs) {
                showOrUpdateNotification(LABEL_RUNNING_BT, true);
                hideForegroundNotification();
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        notifEnabled = CompatPrefs.isDataNotificationEnabled(this);
        if (notifEnabled) {
            showOrUpdateNotification(LABEL_RUNNING_BT, true);
        } else if (startedFgs) {
            showOrUpdateNotification(LABEL_RUNNING_BT, true);
            hideForegroundNotification();
        }
        startSession(btAddr, dnsList, mtu);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "VirtualDataEthService.onDestroy");
        stopSession();
        hideForegroundNotification();
        CommShareTileService.notifyServiceStateChanged(this);
        ctlExecutor.shutdownNow();
        super.onDestroy();
    }

    private synchronized void startSession(String btAddr, String[] dnsList, int mtu) {
        EthSession previous = session;
        if (previous != null && previous.peer.equalsIgnoreCase(btAddr)) {
            return;
        }
        P2pTarget requested = pendingP2p;
        if (previous != null && previous.p2pTarget != null) {
            requested = previous.p2pTarget;
        }
        stopSession();

        EthSession current = new EthSession(btAddr, dnsList, Math.min(mtu, DEFAULT_MTU));
        if (requested != null && current.peer.equalsIgnoreCase(requested.peer)) {
            current.p2pTarget = requested;
            current.pendingP2pId = requested.id;
        }
        session = current;
        running = sRunning = true;
        totalRxBytes.set(0L);
        totalTxBytes.set(0L);
        current.ethThread = new Thread(() -> runEthSessionLoop(current), "TabS9-VData-Eth");
        current.btThread = new Thread(() -> runBluetoothLoop(current), "TabS9-VData-BT");
        current.ethThread.start();
        current.btThread.start();
        if (notifEnabled) ensureSpeedMeterStarted();
        Log.i(TAG, "Started native Ethernet (eth9) session peer=" + btAddr + " mtu=" + current.mtu);
    }

    private synchronized void stopSession() {
        EthSession previous = session;
        session = null;
        pendingP2p = null;
        running = sRunning = false;
        p2pHighSpeedActive = false;
        stopSpeedMeter();
        if (previous == null) return;
        previous.ready = false;
        previous.out = null;
        previous.btSink = null;
        previous.p2pTarget = null;
        previous.pendingP2pId = null;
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

    private synchronized void applyP2pGateway(String gw, String iface, String peer, String id) {
        boolean enable = CompatSupport.isValidP2pGateway(gw) && CompatSupport.isValidP2pIface(iface)
                && !TextUtils.isEmpty(peer) && !TextUtils.isEmpty(id);
        EthSession current = session;
        P2pTarget next = enable ? new P2pTarget(gw.trim(), iface.trim(), peer, id) : null;
        if (next == null && (TextUtils.isEmpty(id) || TextUtils.isEmpty(peer))) return;
        if (current == null || !current.peer.equalsIgnoreCase(peer)) {
            if (next == null && (pendingP2p == null || !pendingP2p.id.equals(id))) return;
            pendingP2p = next;
            return;
        }
        if (next == null && (current.p2pTarget == null || !id.equals(current.p2pTarget.id))) return;
        if (current.p2pTarget != null && next != null && next.id.equals(current.p2pTarget.id)) return;

        current.p2pTarget = next;
        current.pendingP2pId = next != null ? next.id : null;
        if (next == null && p2pHighSpeedActive) {
            p2pHighSpeedActive = false;
            if (running && notifEnabled) showOrUpdateNotification(LABEL_RUNNING_BT, false);
            notifyAll();
        }
        if (current.ready) {
            dispatchP2pCommandAsync(current, next);
        }
    }

    private void dispatchP2pCommandAsync(EthSession current, P2pTarget target) {
        if (ctlExecutor.isShutdown()) return;
        ctlExecutor.execute(() -> {
            try {
                synchronized (VirtualDataEthService.this) {
                    if (session != current || !current.ready || current.p2pTarget != target) return;
                }
                if (target != null) {
                    byte[] payload = encodeP2pPayload(target.gw, target.iface);
                    sendEthFrame(current, ETH_MSG_SET_P2P, payload, 0, payload.length);
                } else {
                    sendEthFrame(current, ETH_MSG_CLEAR_P2P, null, 0, 0);
                }
            } catch (IOException error) {
                Log.w(TAG, "Could not send ETH P2P control command", error);
                synchronized (VirtualDataEthService.this) {
                    if (session == current && target != null && current.p2pTarget == target) {
                        current.p2pTarget = null;
                        current.pendingP2pId = null;
                        sendBridgeFailedBroadcast(target.id);
                    }
                }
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

                byte[][] dnsPair = resolveDnsPair(current.dns);
                byte[] handshake = new byte[32];
                handshake[0] = 'E';
                handshake[1] = 'T';
                handshake[2] = 'H';
                handshake[3] = '2';
                handshake[4] = (byte) ((current.mtu >>> 8) & 0xFF);
                handshake[5] = (byte) (current.mtu & 0xFF);
                System.arraycopy(dnsPair[0], 0, handshake, 8, 4);
                System.arraycopy(dnsPair[1], 0, handshake, 12, 4);
                out.write(handshake);
                out.flush();

                if (in.read() != 1) {
                    throw new IOException("KernelSU eth9 setup rejected");
                }
                sock.setSoTimeout(0);

                P2pTarget initialP2p;
                synchronized (this) {
                    if (attempt.cancelled || session != current) return;
                    current.out = out;
                    current.ready = true;
                    failures = 0;
                    initialP2p = current.p2pTarget;
                    if (initialP2p != null) {
                        current.pendingP2pId = initialP2p.id;
                    }
                    notifyAll();
                }
                Log.i(TAG, "Native Ethernet (eth9) active mtu=" + current.mtu);

                if (initialP2p != null) {
                    byte[] payload = encodeP2pPayload(initialP2p.gw, initialP2p.iface);
                    sendEthFrame(current, ETH_MSG_SET_P2P, payload, 0, payload.length);
                }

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
                        if (len >= 20 && (packet[0] & 0xF0) == 0x40) {
                            PacketSink sink = current.btSink;
                            if (sink != null) {
                                try {
                                    sink.writeIpv4(packet, len);
                                } catch (IOException error) {
                                    synchronized (this) {
                                        if (current.btSink == sink) {
                                            current.btSink = null;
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
                            if (active) {
                                p2pHighSpeedActive = true;
                                current.pendingP2pId = null;
                                CompatSupport.closeQuietly(current.bluetooth);
                                current.bluetooth = null;
                                if (running && notifEnabled) {
                                    showOrUpdateNotification(LABEL_RUNNING_P2P, false);
                                }
                                Log.i(TAG, "Native Ethernet (eth9) switched to 5G Wi-Fi P2P");
                            } else {
                                p2pHighSpeedActive = false;
                                if (current.pendingP2pId != null) {
                                    failedId = current.pendingP2pId;
                                    current.pendingP2pId = null;
                                    if (current.p2pTarget != null && failedId.equals(current.p2pTarget.id)) {
                                        current.p2pTarget = null;
                                    }
                                }
                                if (running && notifEnabled) {
                                    showOrUpdateNotification(LABEL_RUNNING_BT, false);
                                }
                                Log.i(TAG, "Native Ethernet (eth9) using Bluetooth channel");
                            }
                            notifyAll();
                        }
                        if (failedId != null) {
                            sendBridgeFailedBroadcast(failedId);
                        }
                    } else if (type == ETH_MSG_STATS && len == 16) {
                        long rx = readBigEndianLong(packet, 0);
                        long tx = readBigEndianLong(packet, 8);
                        totalRxBytes.set(rx);
                        totalTxBytes.set(tx);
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
                    if (p2pHighSpeedActive) {
                        p2pHighSpeedActive = false;
                        if (running && notifEnabled) {
                            showOrUpdateNotification(LABEL_RUNNING_BT, false);
                        }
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
                        if (session != current || p2pHighSpeedActive || current.bluetooth != sock) continue;
                        current.btSink = sink;
                        failures = 0;
                    }
                    final PacketSink published = sink;
                    tap.runRxLoop(btIn, rxSink, () -> session == current && current.btSink == published);
                } catch (IOException | SecurityException error) {
                    if (session == current && !p2pHighSpeedActive) {
                        Log.w(TAG, "Bluetooth transport ended: " + error.getMessage());
                    }
                } finally {
                    synchronized (this) {
                        if (current.btSink == sink) current.btSink = null;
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
            out.write(type & 0xFF);
            out.write((len >>> 8) & 0xFF);
            out.write(len & 0xFF);
            if (len > 0 && data != null) {
                out.write(data, off, len);
            }
            out.flush();
        }
    }

    private void sendBridgeFailedBroadcast(String requestId) {
        if (TextUtils.isEmpty(requestId)) return;
        Intent failure = new Intent(ACTION_BRIDGE_FAILED)
                .setPackage("com.oplus.padconnect")
                .putExtra(EXTRA_REQUEST_ID, requestId);
        sendBroadcast(failure);
    }

    private void showOrUpdateNotification(String text, boolean forceForeground) {
        synchronized (notifLock) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null && channelCreated.compareAndSet(false, true)) {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID, LABEL_TITLE, NotificationManager.IMPORTANCE_LOW);
                    nm.createNotificationChannel(ch);
                }
                Notification n = new Notification.Builder(this, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                        .setContentTitle(LABEL_TITLE)
                        .setContentText(text)
                        .setOnlyAlertOnce(true)
                        .setOngoing(true)
                        .build();
                if (forceForeground || !foregroundActive) {
                    startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                    foregroundActive = true;
                } else if (nm != null) {
                    nm.notify(NOTIFY_ID, n);
                }
            } catch (Throwable error) {
                Log.w(TAG, "Could not update foreground notification", error);
            }
        }
    }

    private void hideForegroundNotification() {
        synchronized (notifLock) {
            foregroundActive = false;
            try {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } catch (Throwable error) {
                Log.w(TAG, "Could not stop foreground notification", error);
            }
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(NOTIFY_ID);
            } catch (Throwable ignored) {}
        }
    }

    private void ensureSpeedMeterStarted() {
        synchronized (notifLock) {
            if (!running || !notifEnabled) return;
            if (speedThread != null && speedThread.isAlive()) return;
            Thread st = new Thread(this::runSpeedMeterLoop, "TabS9-VData-Speed");
            st.setDaemon(true);
            speedThread = st;
            st.start();
        }
    }

    private void stopSpeedMeter() {
        synchronized (notifLock) {
            if (speedThread != null) {
                speedThread.interrupt();
                speedThread = null;
            }
        }
    }

    private void runSpeedMeterLoop() {
        long lastRx = totalRxBytes.get();
        long lastTx = totalTxBytes.get();
        long lastElapsed = SystemClock.elapsedRealtime();
        String lastText = "";
        int idleTicks = 0;
        while (running && notifEnabled) {
            long sleepMs = idleTicks >= 2 ? SPEED_TICK_IDLE_MS : SPEED_TICK_ACTIVE_MS;
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException ignored) {
                break;
            }
            if (!running || !notifEnabled) break;
            EthSession current = session;
            if (current != null && current.ready) {
                try {
                    sendEthFrame(current, ETH_MSG_STATS, null, 0, 0);
                } catch (IOException ignored) {}
            }
            long now = SystemClock.elapsedRealtime();
            long dt = Math.max(500L, now - lastElapsed);
            long curRx = totalRxBytes.get();
            long curTx = totalTxBytes.get();
            long rxBps = Math.max(0L, ((curRx - lastRx) * 1000L) / dt);
            long txBps = Math.max(0L, ((curTx - lastTx) * 1000L) / dt);
            lastRx = curRx;
            lastTx = curTx;
            lastElapsed = now;
            if (rxBps == 0 && txBps == 0) {
                if (idleTicks < 10) idleTicks++;
            } else {
                idleTicks = 0;
            }
            String base = p2pHighSpeedActive ? LABEL_RUNNING_P2P : LABEL_RUNNING_BT;
            String text = base + " \u00b7 \u2193 " + formatRate(rxBps) + " \u2191 " + formatRate(txBps);
            if (!text.equals(lastText)) {
                lastText = text;
                showOrUpdateNotification(text, false);
            }
        }
    }

    private static byte[] encodeP2pPayload(String gw, String iface) throws IOException {
        byte[] request = new byte[32];
        byte[] gwBytes = gw.getBytes(StandardCharsets.US_ASCII);
        byte[] ifaceBytes = iface.getBytes(StandardCharsets.US_ASCII);
        if (gwBytes.length >= 16 || ifaceBytes.length >= 16) {
            throw new IOException("Invalid P2P bridge parameters");
        }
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

    private static byte[] parsePublicIpv4(String raw) {
        if (TextUtils.isEmpty(raw)) return null;
        String trimmed = raw.trim();
        if (!trimmed.contains(".") || trimmed.contains(":")) return null;
        try {
            InetAddress addr = InetAddress.getByName(trimmed);
            if (!(addr instanceof Inet4Address)) return null;
            byte[] b = addr.getAddress();
            int o0 = b[0] & 0xFF;
            if (o0 == 0 || o0 == 127 || o0 >= 224) return null;
            return b;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String formatRate(long bytesPerSec) {
        if (bytesPerSec >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0));
        }
        if (bytesPerSec >= 1024L) {
            return String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0);
        }
        return bytesPerSec + " B/s";
    }

    private static long readBigEndianLong(byte[] buf, int off) {
        long v = 0L;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (buf[off + i] & 0xFFL);
        }
        return v;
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

    private static void closeSocketQuietly(LocalSocket socket) {
        if (socket == null) return;
        try { socket.shutdownInput(); } catch (IOException ignored) {}
        try { socket.shutdownOutput(); } catch (IOException ignored) {}
        CompatSupport.closeQuietly(socket);
    }
}

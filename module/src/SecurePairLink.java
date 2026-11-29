package local.tabs9.opluscompat;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Works around the One UI 7 inbound RFCOMM SM4 authentication stall for approved peers. */
final class SecurePairLink {
    private static final String TAG = CompatSupport.TAG;
    private static final UUID OBJECT_PUSH = UUID.fromString("00001105-0000-1000-8000-00805f9b34fb");
    private static final long ACL_ARM_WINDOW_MS = 15000L;
    private static final long CONNECT_TIMEOUT_MS = 4500L;
    private static final long HOLD_CONNECTED_MS = 15000L;
    private static final long RECENT_PROBE_DEDUP_MS = 3500L;
    private static final long OUTBOUND_SUPPRESS_MS = 6000L;
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread t = new Thread(runnable, "tabs9-secure-rfcomm-watchdog");
                t.setDaemon(true);
                return t;
            });

    private final Object linkLock = new Object();
    private Thread activeWorker;
    private BluetoothSocket activeSocket;
    private String activeAddress;
    private boolean activeConnecting;
    private String lastProbeAddress;
    private long lastProbeStartedAt;
    private String outboundSuppressAddress;
    private long outboundSuppressUntil;
    private final AtomicBoolean receiverRegistered = new AtomicBoolean();
    private final AtomicReference<ApprovedPeer> awaitingAcl = new AtomicReference<>();
    private static final class ApprovedPeer {
        final String deviceId;
        final String discoveryAddress;
        final long expires = SystemClock.elapsedRealtime() + ACL_ARM_WINDOW_MS;

        ApprovedPeer(String deviceId, String discoveryAddress) {
            this.deviceId = deviceId;
            this.discoveryAddress = discoveryAddress;
        }
    }
    private final ConcurrentHashMap<String, String> peerMacCache = new ConcurrentHashMap<>();

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        // AccessoryFramework 15.6.45, SenselessNetworkingImpl.getConnectionInitiated.
        Class<?> confirmation = Class.forName("be.t", false, loader);
        Class<?> pairDevice = Class.forName("vc.w", false, loader);
        Field stage = confirmation.getField("c");
        Field savedPeer = confirmation.getField("d");
        Field deviceId = pairDevice.getField("b");
        Field classicAddress = pairDevice.getField("e");
        Field discoveryAddress = pairDevice.getField("d");
        Field displayName = pairDevice.getField("h");
        module.hook(confirmation.getDeclaredMethod("invokeSuspend", Object.class)).intercept(chain -> {
            Object continuation = chain.getThisObject();
            // Stage 1 resumes with the result of the original on-screen Allow dialog.
            if (Boolean.TRUE.equals(chain.getArg(0)) && stage.getInt(continuation) == 1
                    && Looper.myLooper() != Looper.getMainLooper()) {
                prepare(savedPeer.get(continuation), deviceId, classicAddress, discoveryAddress, displayName);
            }
            return chain.proceed();
        });

        Class<?> fastPair = Class.forName("yp.g", false, loader);
        Class<?> contract = Class.forName("vc.q0", false, loader);
        Class<?> request = Class.forName("vc.t0", false, loader);
        Class<?> continuation = Class.forName("ly.d", false, loader);
        Class<?> role = Class.forName("vc.y0", false, loader);
        Class<?> transport = Class.forName("rc.j", false, loader);
        Field peer = request.getField("a");
        Field pairRole = request.getField("e");
        Field connector = request.getField("d");
        Object provider = role.getField("b").get(null);
        Object rfcomm = transport.getField("e").get(null);
        // Also run after the OEM pairing stages for a previously authorized peer.
        module.hook(fastPair.getDeclaredMethod("l", contract, request, continuation)).intercept(chain -> {
            Object pairRequest = chain.getArg(1);
            if (pairRequest != null && pairRole.get(pairRequest) == provider
                    && connector.get(pairRequest) == rfcomm && Looper.myLooper() != Looper.getMainLooper()) {
                prepare(peer.get(pairRequest), deviceId, classicAddress, discoveryAddress, displayName);
            }
            return chain.proceed();
        });

        installPeerMacLearner(module, loader, continuation);
        Log.i(TAG, "Installed the Bluetooth link preparation hook");
    }

    /**
     * Cancels any in-flight or held encryption probe socket for the target peer and suppresses
     * ACL-triggered probes briefly so outbound tablet-initiated RFCOMM never collides with a probe.
     */
    void cancelForPeer(String address) {
        Thread workerToStop = null;
        BluetoothSocket socketToClose = null;
        synchronized (linkLock) {
            if (address != null && BluetoothAdapter.checkBluetoothAddress(address)) {
                outboundSuppressAddress = address.toUpperCase(Locale.US);
                outboundSuppressUntil = SystemClock.elapsedRealtime() + OUTBOUND_SUPPRESS_MS;
            }
            if (activeSocket != null
                    && (address == null || address.equalsIgnoreCase(activeAddress))) {
                workerToStop = activeWorker;
                socketToClose = activeSocket;
                activeWorker = null;
                activeSocket = null;
                activeAddress = null;
                activeConnecting = false;
            }
        }
        if (workerToStop != null) workerToStop.interrupt();
        if (socketToClose != null) {
            Log.i(TAG, "Closed active Bluetooth encryption probe before outbound RFCOMM");
            closeQuietly(socketToClose);
        }
    }

    private void installPeerMacLearner(LinkerCompat module, ClassLoader loader, Class<?> continuation) {
        try {
            Class<?> transportProxy = Class.forName("ot.e", false, loader);
            Class<?> accessoryType = Class.forName("qg.a", false, loader);
            Class<?> agentType = Class.forName("kc.a", false, loader);
            Class<?> reqType = Class.forName("kc.y", false, loader);
            Method getTransportType = accessoryType.getMethod("a");
            Method getAddress = accessoryType.getMethod("getAddress");
            Method getProtocolDeviceId = accessoryType.getMethod("getProtocolDeviceId");
            Field reqTransportType = reqType.getField("c");
            Field reqPeerAddress = reqType.getField("d");
            Field reqPeerDvd = reqType.getField("e");

            // Learn dvd -> classic BT MAC whenever a BT RFCOMM accessory connects.
            module.hook(transportProxy.getDeclaredMethod(
                    "n", accessoryType, agentType, String.class, boolean.class)).intercept(chain -> {
                try {
                    Object acc = chain.getArg(0);
                    if (acc != null && Integer.valueOf(2).equals(getTransportType.invoke(acc))) {
                        String addr = (String) getAddress.invoke(acc);
                        byte[] dvdBytes = (byte[]) getProtocolDeviceId.invoke(acc);
                        rememberPeerMac(CompatSupport.toUpperHex(dvdBytes), addr);
                    }
                } catch (Throwable ignored) {}
                return chain.proceed();
            });

            // Also learn dvd -> classic BT MAC on outbound BT RFCOMM openConnection requests.
            module.hook(transportProxy.getDeclaredMethod("i", reqType, continuation)).intercept(chain -> {
                try {
                    Object req = chain.getArg(0);
                    if (req != null && reqTransportType.getInt(req) == 2) {
                        String dvd = (String) reqPeerDvd.get(req);
                        String addr = (String) reqPeerAddress.get(req);
                        rememberPeerMac(CompatSupport.normalizeHex(dvd), addr);
                    }
                } catch (Throwable ignored) {}
                return chain.proceed();
            });
            Log.i(TAG, "Installed classic Bluetooth MAC learner for known peers");
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w(TAG, "Could not install classic Bluetooth MAC learner", error);
        }
    }

    private void prepare(Object device, Field deviceId, Field classicAddress,
                         Field discoveryAddress, Field displayName) throws IllegalAccessException {
        if (!classicAddress.getDeclaringClass().isInstance(device)) return;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            String dvdHex = CompatSupport.toUpperHex((byte[]) deviceId.get(device));
            ApprovedPeer approved = new ApprovedPeer(dvdHex, (String) discoveryAddress.get(device));
            awaitingAcl.set(null);
            String classic = (String) classicAddress.get(device);
            if (dvdHex != null && classic != null && BluetoothAdapter.checkBluetoothAddress(classic)) {
                rememberPeerMac(dvdHex, classic);
            }
            BluetoothDevice phone = bondedPhone(adapter, classic);
            if (phone == null) phone = bondedPhone(adapter, (String) discoveryAddress.get(device));
            if (phone == null) phone = uniqueBondedName(adapter, (String) displayName.get(device));
            if (phone != null) {
                open(phone, true, true);
                return;
            }
            if (adapter != null && classic != null && BluetoothAdapter.checkBluetoothAddress(classic)) {
                Log.i(TAG, "Preparing ephemeral encrypted Bluetooth link for unbonded approved peer");
                open(adapter.getRemoteDevice(classic), false, true);
                return;
            }
            // BLE GATT FastPair does not carry the phone's classic BR/EDR MAC.
            // If we have seen this deviceId over BR/EDR before, start Just-Works encryption
            // asynchronously right now (~1.3s ahead of the phone's L2CAP request) instead of
            // waiting for Android's late ACTION_ACL_CONNECTED broadcast.
            String cachedClassic = lookupPeerMac(dvdHex);
            if (adapter != null && cachedClassic != null && BluetoothAdapter.checkBluetoothAddress(cachedClassic)) {
                BluetoothDevice cachedPhone = adapter.getRemoteDevice(cachedClassic);
                boolean bonded = cachedPhone.getBondState() == BluetoothDevice.BOND_BONDED;
                Log.i(TAG, "Pre-encrypting Bluetooth link using cached classic MAC for peer "
                        + dvdHex + " (bonded=" + bonded + ")");
                open(cachedPhone, bonded, false);
                // Keep ACL fallback armed in case the peer reconnects on a fresh ACL later.
            }
            ensureAclReceiver();
            awaitingAcl.set(approved);
        } catch (IOException | SecurityException error) {
            Log.w(TAG, "Unable to prepare the encrypted Bluetooth link", error);
        }
    }

    private void ensureAclReceiver() {
        if (!receiverRegistered.compareAndSet(false, true)) return;
        try {
            Context app = CompatSupport.currentApplication();
            if (app == null) {
                receiverRegistered.set(false);
                return;
            }
            IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED);
            app.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (intent == null || !BluetoothDevice.ACTION_ACL_CONNECTED.equals(intent.getAction())) return;
                    long now = SystemClock.elapsedRealtime();
                    ApprovedPeer approved = awaitingAcl.get();
                    if (approved == null || now > approved.expires) return;
                    int transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO);
                    if (transport != BluetoothDevice.TRANSPORT_BREDR) return;
                    BluetoothDevice peer = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (peer == null) return;
                    String addr = peer.getAddress();
                    if (addr == null) return;
                    String cachedMac = lookupPeerMac(approved.deviceId);
                    if (cachedMac != null) {
                        if (!addr.equalsIgnoreCase(cachedMac)) return;
                    } else if (!addr.equalsIgnoreCase(approved.discoveryAddress)) {
                        // First-time unbonded peer via BLE GATT FastPair: discoveryAddress is a BLE RPA,
                        // so classic BR/EDR MAC is unknown until first connection. Restrict fallback to
                        // unbonded phone/uncategorized devices so bonded audio/HID peripherals are ignored.
                        if (peer.getBondState() != BluetoothDevice.BOND_NONE) return;
                        BluetoothClass btClass = peer.getBluetoothClass();
                        int major = btClass != null
                                ? btClass.getMajorDeviceClass() : BluetoothClass.Device.Major.UNCATEGORIZED;
                        if (major != BluetoothClass.Device.Major.PHONE
                                && major != BluetoothClass.Device.Major.UNCATEGORIZED) {
                            return;
                        }
                    }
                    synchronized (linkLock) {
                        if (addr != null && addr.equalsIgnoreCase(outboundSuppressAddress)
                                && now < outboundSuppressUntil) {
                            Log.i(TAG, "Skipped ACL encryption probe during active outbound RFCOMM");
                            return;
                        }
                        if (addr != null && addr.equalsIgnoreCase(lastProbeAddress)
                                && (now - lastProbeStartedAt) < RECENT_PROBE_DEDUP_MS) {
                            Log.i(TAG, "Skipped duplicate ACL encryption probe (already pre-encrypted)");
                            return;
                        }
                    }
                    if (!awaitingAcl.compareAndSet(approved, null)) return;
                    boolean bonded = peer.getBondState() == BluetoothDevice.BOND_BONDED;
                    Log.i(TAG, "Triggering Bluetooth link encryption on incoming BR/EDR ACL (bonded=" + bonded + ")");
                    try {
                        open(peer, bonded, false);
                    } catch (IOException | SecurityException error) {
                        Log.w(TAG, "Unable to trigger encryption on incoming BR/EDR ACL", error);
                    }
                }
            }, filter, Context.RECEIVER_EXPORTED);
        } catch (RuntimeException error) {
            receiverRegistered.set(false);
            Log.w(TAG, "Could not register BR/EDR ACL receiver for Bluetooth link preparation", error);
        }
    }

    private void rememberPeerMac(String dvdHex, String mac) {
        if (dvdHex == null || dvdHex.isEmpty() || mac == null || !BluetoothAdapter.checkBluetoothAddress(mac)) return;
        String upperMac = mac.toUpperCase(Locale.US);
        String prev = peerMacCache.put(dvdHex, upperMac);
        if (upperMac.equals(prev)) return;
        if (CompatSupport.putGlobalSetting(
                CompatSupport.currentApplication(), CompatPrefs.KEY_BT_MAC_PREFIX + dvdHex, upperMac)) {
            Log.i(TAG, "Cached classic Bluetooth MAC for peer " + dvdHex);
        }
    }

    private String lookupPeerMac(String dvdHex) {
        if (dvdHex == null || dvdHex.isEmpty()) return null;
        String cached = peerMacCache.get(dvdHex);
        if (cached != null) return cached;
        String val = CompatSupport.getGlobalSetting(
                CompatSupport.currentApplication(), CompatPrefs.KEY_BT_MAC_PREFIX + dvdHex);
        if (val != null && BluetoothAdapter.checkBluetoothAddress(val)) {
            String upper = val.toUpperCase(Locale.US);
            peerMacCache.put(dvdHex, upper);
            return upper;
        }
        return null;
    }

    private static BluetoothDevice bondedPhone(BluetoothAdapter adapter, String address) {
        if (adapter == null || address == null || !BluetoothAdapter.checkBluetoothAddress(address)) return null;
        BluetoothDevice phone = adapter.getRemoteDevice(address);
        return phone.getBondState() == BluetoothDevice.BOND_BONDED ? phone : null;
    }

    private static BluetoothDevice uniqueBondedName(BluetoothAdapter adapter, String name) {
        // BLE can use a private address. Only an unambiguous pre-existing system bond is eligible.
        if (adapter == null || name == null || name.isEmpty()) return null;
        BluetoothDevice match = null;
        for (BluetoothDevice device : adapter.getBondedDevices()) {
            if (!name.equals(device.getName())) continue;
            if (match != null) return null;
            match = device;
        }
        return match;
    }

    private void open(BluetoothDevice phone, boolean bonded, boolean waitReady) throws IOException {
        String targetAddr = phone.getAddress();
        Thread prevWorker;
        BluetoothSocket prevSocket;
        long now = SystemClock.elapsedRealtime();
        synchronized (linkLock) {
            if (activeConnecting && targetAddr != null && targetAddr.equalsIgnoreCase(activeAddress)) {
                return;
            }
            prevWorker = activeWorker;
            prevSocket = activeSocket;
            activeWorker = null;
            activeSocket = null;
            activeAddress = null;
            activeConnecting = false;
            lastProbeAddress = targetAddr;
            lastProbeStartedAt = now;
        }
        if (prevWorker != null) prevWorker.interrupt();
        if (prevSocket != null) closeQuietly(prevSocket);

        final BluetoothSocket socket;
        if (bonded) {
            socket = phone.createRfcommSocketToServiceRecord(OBJECT_PUSH);
        } else {
            socket = phone.createInsecureRfcommSocketToServiceRecord(OBJECT_PUSH);
            enableEphemeralEncryption(socket);
        }

        final CountDownLatch ready = new CountDownLatch(1);
        final ScheduledFuture<?> watchdog = WATCHDOG.schedule(() -> {
            boolean stillConnecting;
            synchronized (linkLock) {
                stillConnecting = (activeSocket == socket && activeConnecting);
            }
            if (stillConnecting) {
                Log.i(TAG, "Closing stalled Bluetooth encryption probe socket after "
                        + CONNECT_TIMEOUT_MS + "ms");
                closeQuietly(socket);
            }
        }, CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);

        Thread worker = new Thread(() -> {
            // Use Android's encrypted RFCOMM connection (ephemeral Just Works when unbonded).
            // No OBEX application data is sent.
            try (BluetoothSocket link = socket) {
                link.connect();
                watchdog.cancel(false);
                synchronized (linkLock) {
                    if (activeSocket == socket) activeConnecting = false;
                }
                Log.i(TAG, "Encrypted Bluetooth link ready for the approved peer (bonded=" + bonded + ")");
                ready.countDown();
                Thread.sleep(HOLD_CONNECTED_MS);
            } catch (IOException | SecurityException error) {
                Log.i(TAG, "Encrypted Bluetooth link closed or unavailable (bonded=" + bonded + "): "
                        + error.getMessage());
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } finally {
                watchdog.cancel(false);
                ready.countDown();
                synchronized (linkLock) {
                    if (activeSocket == socket) {
                        activeWorker = null;
                        activeSocket = null;
                        activeAddress = null;
                        activeConnecting = false;
                    }
                }
            }
        }, "tabs9-secure-rfcomm");
        worker.setDaemon(true);
        synchronized (linkLock) {
            activeWorker = worker;
            activeSocket = socket;
            activeAddress = targetAddr;
            activeConnecting = true;
        }
        worker.start();
        if (!waitReady) return;
        try {
            if (!ready.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) closeQuietly(socket);
        } catch (InterruptedException error) {
            closeQuietly(socket);
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(BluetoothSocket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {}
    }

    private static void enableEphemeralEncryption(BluetoothSocket socket) {
        try {
            // Set SEC_FLAG_AUTH | SEC_FLAG_ENCRYPT without SEC_FLAG_AUTH_MITM (mitm=0)
            // and skip SDP (direct RFCOMM channel 12, zero UUID) so Just-Works ephemeral
            // encryption starts immediately upon BR/EDR ACL before the peer's L2CAP req.
            setField(socket, "mAuth", true);
            setField(socket, "mEncrypt", true);
            setField(socket, "mAuthMitm", false);
            setField(socket, "mPort", 12);
            setField(socket, "mUuid", new ParcelUuid(new UUID(0L, 0L)));
            Log.i(TAG, "Enabled zero-SDP Just-Works encryption (auth+encrypt, mitm=false) on RFCOMM socket");
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w(TAG, "Could not configure Just-Works encryption on insecure RFCOMM socket", error);
        }
    }

    private static void setField(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = BluetoothSocket.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}

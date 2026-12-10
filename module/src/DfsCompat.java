package local.tabs9.opluscompat;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 1 adapter for OPPO Cross-Device File Management (com.oplus.dfs 15.1.0) on One UI 7.
 *
 * Enables server-side (Phone -> Tablet) file browsing & management via DfsProviderJobService and
 * GrpcChannelServer without requiring ColorOS's system OplusStorageManager or OplusWifiManager:
 * 1. Skips loading libjni_fuse_dfs.so (which links non-public libc++.so) and stubs all FuseFS JNI
 *    methods so neither teardown (native_clear_cache in onPeerAgentDown) nor file writes
 *    (native_utimes in GrpcChannelServer) can throw UnsatisfiedLinkError.
 * 2. Supplies a valid stub android.os.storage.OplusStorageManager instance to DfsService and
 *    DfsProviderJobService so startup/teardown never self-exits on missing system service.
 * 3. Safely short-circuits local /mnt/dfs FUSE mount/unmount in Phase 1 (server-only mode) so
 *    FuseFS never NPEs on a null mountDfsFuse() descriptor or blocks waiting for a FUSE daemon.
 * 4. Ensures BT control-channel teardown on DfsProviderJobService always triggers clean process
 *    exit when no local client is bound, preventing zombie process state across reconnects.
 * 5. Keeps com.oplus.dfs exempt from Samsung One UI's 5-second screen-off FreecessController (LEV)
 *    cgroup freeze during active sessions via an AccessoryFramework-hosted AIDL Binder heartbeat
 *    (IDeathCallback.getAppName), preventing StreamTransfer POSIX pipe reads (FILEOP/read2) from
 *    deadlocking when the user scrolls through tablet files on the phone.
 * 6. Bypasses OplusWifiManager D2D-when-STA-disabled checks cleanly.
 * 7. Guards ForegroundService background startup against Android 15 FGS restrictions.
 * 8. Keeps remote ColorOS 17 phones' com.oplus.dfs unfrozen from OplusHansManager (LcdOn 12s
 *    battery-mode freezer) during active Wi-Fi P2P browsing via an idle-aware 1.5s 1-byte
 *    channel-120 wake frame (delivered via AccessoryFramework's synchronous IServiceChannelCallback
 *    Binder, which triggers kernel HANS SyncBinder unfreeze before the 5s FUSE/StreamReceiver
 *    timeouts can fire, and is discarded safely by ICDF.PacketAssemble with zero side effects).
 */
final class DfsCompat {
    private static final String TAG = "TabS9Oplus";
    private static final String DFS_PKG = "com.oplus.dfs";
    private static final int TRANSPORT_WIFI_P2P = 1;
    private static final int TRANSPORT_BT = 2;
    private static final int TRANSPORT_WIFI_LAN = 8;
    private static final int MSG_PEER_AGENT_DOWN = 10;
    static final long FREECESS_KEEPALIVE_INTERVAL_MS = 1500L;
    static final long PEER_HANS_KEEPALIVE_INTERVAL_MS = 2500L;
    private static final byte[] PEER_WAKE_PAYLOAD = new byte[] { 0 };

    private static final Object KEEPALIVE_LOCK = new Object();
    private static Handler sKeepAliveHandler;
    private static int sKeepAliveGeneration;
    private static Runnable sKeepAliveTask;
    private static IBinder sTrackedDfsBinder;
    private static IBinder.DeathRecipient sTrackedDeathRecipient;
    private static boolean sFreecessScreenReceiverRegistered;
    private static boolean sTabletScreenInteractive = true;

    private static final Object PEER_WAKE_LOCK = new Object();
    private static final Map<Object, PeerWakeState> sPeerWakeStates = new IdentityHashMap<>();
    private static final ThreadLocal<Boolean> sSendingPeerWake = new ThreadLocal<>();
    private static Handler sPeerWakeHandler;

    private static final class PeerWakeState {
        final Object sendLock = new Object();
        final String peerUuid;
        volatile long lastActivityMs;
        volatile boolean stopped;
        Runnable task;

        PeerWakeState(String peerUuid, long nowMs) {
            this.peerUuid = peerUuid;
            this.lastActivityMs = nowMs;
        }
    }

    static boolean isPeerWakeTransport(int transportType) {
        return transportType == TRANSPORT_WIFI_P2P || transportType == TRANSPORT_WIFI_LAN;
    }

    /**
     * Returns 0 when an idle keep-alive wake frame is due immediately, or the positive delay in ms
     * until {@code intervalMs} will have elapsed since {@code lastActivityMs}.
     */
    static long computePeerWakeDelayMs(long nowMs, long lastActivityMs, long intervalMs) {
        if (intervalMs <= 0L) {
            return 0L;
        }
        long elapsed = nowMs - lastActivityMs;
        if (elapsed <= 0L) {
            return intervalMs;
        }
        if (elapsed >= intervalMs) {
            return 0L;
        }
        return intervalMs - elapsed;
    }

    /**
     * Installed in com.heytap.accessory (system priv-app, exempt from One UI FreecessController).
     * While com.oplus.dfs is connected to AccessoryFramework, periodically issues a lightweight
     * synchronous AIDL Binder call (IDeathCallback.getAppName) every 500ms so Samsung's 5s LEV
     * screen-off freezer can never hold com.oplus.dfs frozen across a StreamTransfer (FILEOP/read2
     * uses a POSIX pipe rather than Binder IPC, so a frozen com.oplus.dfs otherwise deadlocks Phone
     * File Manager). Stops immediately via DeathRecipient as soon as com.oplus.dfs exits.
     */
    static void installInAccessory(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> frameworkService = Class.forName(
                    "com.oplus.pantaconnect.datatrans.platform.services.FrameworkService",
                    false, loader);
            Class<?> deathCallbackCls = Class.forName(
                    "com.heytap.accessory.api.IDeathCallback", false, loader);
            Method registerDeath = frameworkService.getDeclaredMethod(
                    "a", long.class, String.class, deathCallbackCls);
            Method getAppName = deathCallbackCls.getMethod("getAppName");

            module.hook(registerDeath).intercept(chain -> {
                Object result = chain.proceed();
                Object pkg = chain.getArg(1);
                Object callback = chain.getArg(2);
                if (DFS_PKG.equals(pkg) && callback instanceof IInterface) {
                    startFreecessKeepAlive((IInterface) callback, getAppName);
                }
                return result;
            });
            module.log(Log.INFO, TAG, "Installed com.oplus.dfs Freecess keep-alive in com.heytap.accessory");
        } catch (ReflectiveOperationException error) {
            module.log(Log.WARN, TAG, "Could not install com.oplus.dfs Freecess keep-alive", error);
        }
        try {
            Method appOnCreate = Application.class.getDeclaredMethod("onCreate");
            module.hook(appOnCreate).intercept(chain -> {
                Object result = chain.proceed();
                Object self = chain.getThisObject();
                if (self instanceof Application) {
                    DfsFtpServer.initPreferenceObserver((Application) self);
                }
                return result;
            });
        } catch (ReflectiveOperationException error) {
            module.log(Log.WARN, TAG, "Could not hook Application.onCreate for DFS FTP preference", error);
            DfsFtpServer.startIfNeeded();
        }
    }

    private static void startFreecessKeepAlive(IInterface callback, Method getAppName) {
        IBinder binder = callback.asBinder();
        if (binder == null || !binder.isBinderAlive()) {
            return;
        }
        synchronized (KEEPALIVE_LOCK) {
            ensureFreecessScreenReceiverLocked();
            stopFreecessKeepAliveLocked(false);
            if (sKeepAliveHandler == null) {
                HandlerThread thread = new HandlerThread("TabS9DfsKeepAlive");
                thread.start();
                sKeepAliveHandler = new Handler(thread.getLooper());
            }
            final int gen = ++sKeepAliveGeneration;
            IBinder.DeathRecipient recipient = () -> {
                synchronized (KEEPALIVE_LOCK) {
                    if (sKeepAliveGeneration == gen) {
                        stopFreecessKeepAliveLocked(true);
                    }
                }
            };
            try {
                binder.linkToDeath(recipient, 0);
            } catch (RemoteException dead) {
                return;
            }
            sTrackedDfsBinder = binder;
            sTrackedDeathRecipient = recipient;
            Runnable task = new Runnable() {
                @Override
                public void run() {
                    synchronized (KEEPALIVE_LOCK) {
                        if (sKeepAliveGeneration != gen || sTabletScreenInteractive) {
                            return;
                        }
                    }
                    boolean alive = false;
                    try {
                        if (binder.isBinderAlive()) {
                            getAppName.invoke(callback);
                            alive = true;
                        }
                    } catch (InvocationTargetException error) {
                        if (!(error.getCause() instanceof RemoteException)) {
                            Log.w(TAG, "DFS Freecess keep-alive invocation error", error.getCause());
                        }
                    } catch (Throwable error) {
                        Log.w(TAG, "DFS Freecess keep-alive failed", error);
                    }
                    synchronized (KEEPALIVE_LOCK) {
                        if (sKeepAliveGeneration != gen) {
                            return;
                        }
                        if (!alive) {
                            stopFreecessKeepAliveLocked(true);
                        } else if (!sTabletScreenInteractive) {
                            sKeepAliveHandler.postDelayed(this, FREECESS_KEEPALIVE_INTERVAL_MS);
                        }
                    }
                }
            };
            sKeepAliveTask = task;
            if (!sTabletScreenInteractive) {
                Log.i(TAG, "DFS Freecess keep-alive started for com.oplus.dfs (screen-off, interval="
                        + FREECESS_KEEPALIVE_INTERVAL_MS + "ms)");
                sKeepAliveHandler.postDelayed(task, FREECESS_KEEPALIVE_INTERVAL_MS);
            } else {
                Log.i(TAG, "DFS Freecess keep-alive armed for com.oplus.dfs (paused while screen-on)");
            }
        }
    }

    private static void ensureFreecessScreenReceiverLocked() {
        if (sFreecessScreenReceiverRegistered) {
            return;
        }
        Context ctx = CompatSupport.currentApplication();
        if (ctx == null) {
            sTabletScreenInteractive = false;
            return;
        }
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                sTabletScreenInteractive = pm.isInteractive();
            }
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    boolean interactive = Intent.ACTION_SCREEN_ON.equals(intent.getAction());
                    synchronized (KEEPALIVE_LOCK) {
                        sTabletScreenInteractive = interactive;
                        if (sKeepAliveHandler == null || sKeepAliveTask == null) {
                            return;
                        }
                        sKeepAliveHandler.removeCallbacks(sKeepAliveTask);
                        if (!interactive) {
                            Log.i(TAG, "DFS Freecess keep-alive resumed on screen-off");
                            sKeepAliveHandler.postDelayed(
                                    sKeepAliveTask, FREECESS_KEEPALIVE_INTERVAL_MS);
                        } else {
                            Log.i(TAG, "DFS Freecess keep-alive paused on screen-on");
                        }
                    }
                }
            }, filter, Context.RECEIVER_EXPORTED);
            sFreecessScreenReceiverRegistered = true;
        } catch (Throwable error) {
            sTabletScreenInteractive = false;
            Log.w(TAG, "Could not register DFS screen-state receiver; keeping Freecess heartbeat active", error);
        }
    }

    private static void stopFreecessKeepAliveLocked(boolean logStop) {
        if (sKeepAliveHandler != null && sKeepAliveTask != null) {
            sKeepAliveHandler.removeCallbacks(sKeepAliveTask);
        }
        sKeepAliveTask = null;
        if (sTrackedDfsBinder != null && sTrackedDeathRecipient != null) {
            try {
                sTrackedDfsBinder.unlinkToDeath(sTrackedDeathRecipient, 0);
            } catch (RuntimeException ignored) {
            }
        }
        boolean wasActive = sTrackedDfsBinder != null;
        sTrackedDfsBinder = null;
        sTrackedDeathRecipient = null;
        if (logStop && wasActive) {
            Log.i(TAG, "DFS Freecess keep-alive stopped (com.oplus.dfs exited)");
        }
    }

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        adaptNativeFuseLibrary(module);
        Object storageStub = createStorageManagerStub(loader);
        adaptStorageManagerLookup(module, loader, storageStub);
        adaptFuseMountStub(module, loader);
        adaptProviderDisconnectTeardown(module, loader);
        adaptWifiD2dCheck(module, loader);
        adaptForegroundServiceGuard(module, loader);
        adaptPeerHansKeepAlive(module, loader);
        adaptClientServiceInit(module, loader);
        DfsBinderBridge.install(module, loader);
        module.log(Log.INFO, TAG, "Installed com.oplus.dfs bidirectional adapter (server + loopback FTP client)");
    }

    /**
     * libjni_fuse_dfs.so dynamically links system libc++.so which is outside the public /data/app
     * linker namespace. Skipping the load prevents FuseFS.<clinit> from catching UnsatisfiedLinkError
     * and calling StateMachine enforce-exit (System.exit(0)); all FuseFS native_* entry points are
     * stubbed in adaptFuseMountStub().
     */
    private void adaptNativeFuseLibrary(LinkerCompat module) throws ReflectiveOperationException {
        Method loadLib = System.class.getDeclaredMethod("loadLibrary", String.class);
        module.hook(loadLib).intercept(chain -> {
            if ("jni_fuse_dfs".equals(chain.getArg(0))) {
                Log.i(TAG, "DFS Phase 1: skipping libjni_fuse_dfs.so load (server-only mode)");
                return null;
            }
            return chain.proceed();
        });
    }

    private static Object createStorageManagerStub(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> storageMgr = Class.forName("android.os.storage.OplusStorageManager", false, loader);
        Constructor<?> ctor = storageMgr.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private void adaptStorageManagerLookup(LinkerCompat module, ClassLoader loader, Object storageStub)
            throws ReflectiveOperationException {
        Class<?> dfsService = Class.forName("com.oplus.dfs.service.DfsService", false, loader);
        Method serviceGetter = dfsService.getDeclaredMethod("d");
        module.hook(serviceGetter).intercept(chain -> storageStub);

        Class<?> providerService = Class.forName(
                "com.oplus.dfs.service.p2p.DfsProviderJobService", false, loader);
        Method providerGetter = providerService.getDeclaredMethod("getOplusStorageManagerClass");
        module.hook(providerGetter).intercept(chain -> storageStub);
    }

    private void adaptFuseMountStub(LinkerCompat module, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> fuseFs = Class.forName("com.oplus.dfs.fuseFs.FuseFS", false, loader);
        Field isMountField = fuseFs.getDeclaredField("mIsMount");
        isMountField.setAccessible(true);
        Method notifyMount = fuseFs.getDeclaredMethod("notifyMount");
        notifyMount.setAccessible(true);
        Method mount = fuseFs.getDeclaredMethod("mount");
        module.hook(mount).intercept(chain -> {
            Object self = chain.getThisObject();
            if (self != null) {
                try {
                    if (!isMountField.getBoolean(self)) {
                        isMountField.setBoolean(self, true);
                        notifyMount.invoke(self);
                    }
                } catch (Throwable error) {
                    Log.w(TAG, "DFS virtual mount state update failed", error);
                }
            }
            Log.i(TAG, "DFS: virtual mount ready (skipping /mnt/dfs FUSE daemon)");
            return null;
        });

        Method execUnMount = fuseFs.getDeclaredMethod("execUnMount");
        module.hook(execUnMount).intercept(chain -> 0);

        // Stub all JNI methods on FuseFS since libjni_fuse_dfs.so is not loaded in Phase 1.
        // Without native_clear_cache stubbed, DfsConsumerJobService.onPeerAgentDown() throws
        // UnsatisfiedLinkError before reaching StateMachine.f0(10), leaving a zombie process
        // that breaks every subsequent reconnect from the phone.
        hookNativeIntZero(module, fuseFs, "native_clear_cache", String.class, String.class);
        hookNativeIntZero(module, fuseFs, "native_fuse_release");
        hookNativeIntZero(module, fuseFs, "native_fuse_start",
                Object.class, int.class, int.class, boolean.class);
        hookNativeIntZero(module, fuseFs, "native_put_open_filepath", String.class);
        hookNativeIntZero(module, fuseFs, "native_remove_open_filepath", String.class);
        hookNativeIntZero(module, fuseFs, "native_send_record_filepath", String.class);
        hookNativeIntZero(module, fuseFs, "native_truncate_file", String.class, long.class);

        try {
            Method daemonStarted = fuseFs.getDeclaredMethod("native_dfsdaemon_is_started");
            module.hook(daemonStarted).intercept(chain -> false);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook FuseFS.native_dfsdaemon_is_started", error);
        }

        // Preserve file timestamps in Java when the phone writes/copies files to the tablet.
        try {
            Method nativeUtimes = fuseFs.getDeclaredMethod(
                    "native_utimes", String.class, long.class, long.class, long.class, long.class);
            module.hook(nativeUtimes).intercept(chain -> {
                String path = (String) chain.getArg(0);
                long mtimeSec = (Long) chain.getArg(3);
                long mtimeNsec = (Long) chain.getArg(4);
                if (path != null && mtimeSec > 0L) {
                    long mtimeMs = mtimeSec * 1000L + (mtimeNsec / 1_000_000L);
                    if (mtimeMs >= 0L) {
                        new File(path).setLastModified(mtimeMs);
                    }
                }
                return 0;
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook FuseFS.native_utimes", error);
        }
    }

    private void hookNativeIntZero(
            LinkerCompat module, Class<?> targetClass, String name, Class<?>... params) {
        try {
            Method method = targetClass.getDeclaredMethod(name, params);
            module.hook(method).intercept(chain -> 0);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook " + targetClass.getSimpleName() + "." + name, error);
        }
    }

    /**
     * Fallback teardown guard: if the peer drops the BT control channel on DfsProviderJobService
     * before DfsConsumerJobService established its reverse BT channel (so Consumer.onPeerAgentDown
     * won't fire), trigger StateMachine peer-agent-down exit once no local client is bound.
     */
    private void adaptProviderDisconnectTeardown(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> peerAgentCls = Class.forName("com.oplus.ocs.icdf.model.PeerAgent", false, loader);
            Class<?> providerCls = Class.forName(
                    "com.oplus.dfs.service.p2p.DfsProviderJobService", false, loader);
            Method onPeerAgentDown = providerCls.getDeclaredMethod(
                    "onPeerAgentDown", peerAgentCls, int.class);
            Method getPeerAccessory = peerAgentCls.getMethod("getPeerAccessory");
            Class<?> globalMgrCls = Class.forName("i7.a", false, loader);
            Method globalMgrGet = globalMgrCls.getDeclaredMethod("i");
            Method isExiting = globalMgrCls.getDeclaredMethod("b");
            Class<?> stateMachineCls = Class.forName("h7.q", false, loader);
            Method smGet = stateMachineCls.getDeclaredMethod("v");
            Method smSend = stateMachineCls.getDeclaredMethod("f0", int.class);
            Field localBindCountField = stateMachineCls.getDeclaredField("B");
            localBindCountField.setAccessible(true);

            Handler mainHandler = new Handler(Looper.getMainLooper());
            module.hook(onPeerAgentDown).intercept(chain -> {
                Object result = chain.proceed();
                Object peerAgent = chain.getArg(0);
                if (peerAgent != null) {
                    try {
                        Object accessory = getPeerAccessory.invoke(peerAgent);
                        if (accessory != null) {
                            int transport = (Integer) accessory.getClass()
                                    .getMethod("getTransportType")
                                    .invoke(accessory);
                            if (transport == TRANSPORT_BT) {
                                mainHandler.postDelayed(() -> {
                                    try {
                                        Object gm = globalMgrGet.invoke(null);
                                        boolean exiting = gm != null && (Boolean) isExiting.invoke(gm);
                                        Object sm = smGet.invoke(null);
                                        int localBinds = sm != null ? localBindCountField.getInt(sm) : 0;
                                        if (!exiting && localBinds <= 0 && sm != null) {
                                            Log.i(TAG, "DFS Phase 1: BT provider down with no consumer exit; triggering clean StateMachine exit");
                                            smSend.invoke(sm, MSG_PEER_AGENT_DOWN);
                                        }
                                    } catch (Throwable error) {
                                        Log.w(TAG, "DFS Phase 1 fallback teardown failed", error);
                                    }
                                }, 250L);
                            }
                        }
                    } catch (Throwable error) {
                        Log.w(TAG, "DFS Phase 1 provider disconnect check failed", error);
                    }
                }
                return result;
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook DfsProviderJobService.onPeerAgentDown teardown guard", error);
        }
    }

    private void adaptWifiD2dCheck(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> globalMgr = Class.forName("i7.a", false, loader);
            Method checkD2d = globalMgr.getDeclaredMethod("c", Context.class);
            module.hook(checkD2d).intercept(chain -> false);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook GlobalManager.c(Context) D2D check", error);
        }
    }

    /**
     * Enables com.oplus.dfs client-mode initialization on One UI 7 when DfsFtpServer binds
     * DfsService on demand:
     * 1. i7.a.h(Context) -> true (bypass ColorOS EnhancementService toggle check in DfsService.onCreate)
     * 2. r7.a.b() -> false (bypass ColorOS SoftAP reflection on Wi-Fi-only Tab S9)
     * 3. IDfsServiceImpl.E1(deviceType, "*", list) -> auto-select the first CONNECTED + SAME_ACCOUNT
     *    peer device (preferring PHONE) so DfsBinderBridge does not hardcode a phone name.
     */
    private void adaptClientServiceInit(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> globalMgr = Class.forName("i7.a", false, loader);
            Method enhancementCheck = globalMgr.getDeclaredMethod("h", Context.class);
            module.hook(enhancementCheck).intercept(chain -> true);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook GlobalManager.h(Context) EnhancementService check", error);
        }
        try {
            Class<?> wifiUtil = Class.forName("r7.a", false, loader);
            Method softApCheck = wifiUtil.getDeclaredMethod("b");
            module.hook(softApCheck).intercept(chain -> false);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook r7.a.b() SoftAP check", error);
        }
        try {
            Class<?> idfsImpl = Class.forName("com.oplus.dfs.service.IDfsServiceImpl", false, loader);
            Class<?> globalMgrCls = Class.forName("i7.a", false, loader);
            Method globalMgrGet = globalMgrCls.getDeclaredMethod("i");
            Field globalMgrDeviceField = globalMgrCls.getDeclaredField("l");
            globalMgrDeviceField.setAccessible(true);
            Method globalMgrSetFound = globalMgrCls.getDeclaredMethod("Q", boolean.class);
            Method globalMgrPost = globalMgrCls.getDeclaredMethod("d", Runnable.class);
            Class<?> connectRunnableCls = Class.forName("com.oplus.dfs.service.IDfsServiceImpl$c", false, loader);
            Constructor<?> connectRunnableCtor = connectRunnableCls.getDeclaredConstructor(idfsImpl);
            connectRunnableCtor.setAccessible(true);
            Method matchDevice = idfsImpl.getDeclaredMethod("E1", int.class, String.class, List.class);
            module.hook(matchDevice).intercept(chain -> {
                String requestedName = (String) chain.getArg(1);
                Object rawList = chain.getArg(2);
                if (!DfsFtpBridgeProtocol.AUTO_DEVICE_WILDCARD.equals(requestedName)
                        || !(rawList instanceof List<?>)) {
                    return chain.proceed();
                }
                List<?> devices = (List<?>) rawList;
                Object chosen = selectAutoConnectPeer(devices);
                if (chosen == null) {
                    return chain.proceed();
                }
                try {
                    Enum<?> typeEnum = (Enum<?>) chosen.getClass().getMethod("getDeviceType").invoke(chosen);
                    String name = (String) chosen.getClass().getMethod("getDisplayName").invoke(chosen);
                    Object acctState = chosen.getClass().getMethod("getAccountState").invoke(chosen);
                    boolean sameAcct = (acctState instanceof Enum<?>)
                            && "SAME_ACCOUNT".equals(((Enum<?>) acctState).name());
                    int ordinal = typeEnum != null ? typeEnum.ordinal() : (Integer) chain.getArg(0);
                    Log.i(TAG, "DFS FTP bridge: auto-selected connected peer type=" + ordinal
                            + " name=" + name + " sameAcct=" + sameAcct);
                    if (sameAcct) {
                        return chain.proceed(new Object[] { ordinal, name != null ? name : "", devices });
                    }
                    // AccessoryFramework can transiently report DIFFERENT_ACCOUNT for a paired
                    // same-account phone after restart; mirror IDfsServiceImpl.E1 match path directly.
                    Object gm = globalMgrGet.invoke(null);
                    globalMgrDeviceField.set(gm, chosen);
                    globalMgrSetFound.invoke(gm, Boolean.TRUE);
                    Runnable connectTask = (Runnable) connectRunnableCtor.newInstance(chain.getThisObject());
                    globalMgrPost.invoke(gm, connectTask);
                    return null;
                } catch (Throwable error) {
                    Log.w(TAG, "DFS FTP bridge: failed reading selected DisplayDevice", error);
                    return chain.proceed();
                }
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook IDfsServiceImpl.E1 auto-device selector", error);
        }
    }

    private static Object selectAutoConnectPeer(List<?> devices) {
        Object sameAcctOther = null;
        Object anyConnectedPhone = null;
        Object anyConnectedOther = null;
        for (Object dev : devices) {
            if (dev == null) continue;
            try {
                Object devState = dev.getClass().getMethod("getDeviceState").invoke(dev);
                if (!(devState instanceof Enum<?>) || !"CONNECTED".equals(((Enum<?>) devState).name())) {
                    continue;
                }
                Object acctState = dev.getClass().getMethod("getAccountState").invoke(dev);
                boolean sameAcct = (acctState instanceof Enum<?>)
                        && "SAME_ACCOUNT".equals(((Enum<?>) acctState).name());
                Object devType = dev.getClass().getMethod("getDeviceType").invoke(dev);
                boolean isPhone = (devType instanceof Enum<?>)
                        && ((Enum<?>) devType).name().contains("PHONE");
                if (sameAcct && isPhone) {
                    return dev;
                }
                if (isPhone && anyConnectedPhone == null) {
                    anyConnectedPhone = dev;
                } else if (sameAcct && sameAcctOther == null) {
                    sameAcctOther = dev;
                } else if (anyConnectedOther == null) {
                    anyConnectedOther = dev;
                }
            } catch (Throwable ignored) {
            }
        }
        if (anyConnectedPhone != null) return anyConnectedPhone;
        if (sameAcctOther != null) return sameAcctOther;
        return anyConnectedOther;
    }

    private void adaptForegroundServiceGuard(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> notifHelper = Class.forName("o7.a", false, loader);
            Method startFgs = notifHelper.getDeclaredMethod("a", Context.class);
            module.hook(startFgs).intercept(chain -> {
                try {
                    return chain.proceed();
                } catch (RuntimeException error) {
                    Log.w(TAG, "DFS ForegroundService start blocked by One UI; continuing in background", error);
                    return null;
                }
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook NotificationHelper.a(Context) FGS guard", error);
        }
    }

    /**
     * Prevents uncharged ColorOS 17 phones from freezing their own /mnt/dfs FUSE daemon
     * (com.oplus.dfs) via OplusHansManager (LcdOn targetId=1 after 12s: R=5s + M=7s) while the
     * phone's File Manager is actively browsing or streaming tablet files.
     *
     * Because /dev/fuse and StreamTransfer POSIX pipes do not cross Binder, HANS never wakes the
     * phone's com.oplus.dfs once frozen -- causing 5s StreamReceiver pipe timeouts (errorCode 15)
     * and __fuse_simple_request ANRs. Sending a 1-byte frame over the active P2P channel-120
     * transport whenever it has been idle for >= 1.5s causes the phone's unfrozen
     * com.heytap.accessory to deliver a synchronous IServiceChannelCallback Binder call that
     * immediately wakes com.oplus.dfs (reason: SyncBinder), while ICDF.PacketAssemble discards
     * frames with length <= 8 cleanly with zero protocol or idle-timeout side effects.
     */
    private void adaptPeerHansKeepAlive(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> transportCls = Class.forName(
                    "com.oplus.ocs.icdf.commonchannel.oaf.i", false, loader);
            Class<?> oafPeerAgentCls = Class.forName(
                    "com.oplus.ocs.icdf.model.OafPeerAgent", false, loader);
            Class<?> oafSocketCls = Class.forName(
                    "com.oplus.ocs.icdf.commonchannel.oaf.inner.OAFConnectionSocket", false, loader);
            Class<?> innerACls = Class.forName(
                    "com.oplus.ocs.icdf.commonchannel.oaf.inner.a", false, loader);
            Class<?> t7bCls = Class.forName("t7.b", false, loader);

            Constructor<?> ctor = transportCls.getDeclaredConstructor(
                    oafPeerAgentCls, oafSocketCls, innerACls, int.class, t7bCls);
            Method getPeerAgent = transportCls.getDeclaredMethod("b");
            Method isClosed = transportCls.getDeclaredMethod("isClosed");
            Method closeMethod = transportCls.getDeclaredMethod("close");
            Method sendBytes2 = transportCls.getDeclaredMethod("sendBytes", byte[].class, boolean.class);
            Method sendBytes3 = transportCls.getDeclaredMethod(
                    "sendBytes", int.class, byte[].class, boolean.class);
            Field uuidField = transportCls.getDeclaredField("d");
            uuidField.setAccessible(true);

            module.hook(ctor).intercept(chain -> {
                Object result = chain.proceed();
                Object transport = chain.getThisObject();
                if (transport != null) {
                    try {
                        int transportType = resolveTransportType(getPeerAgent.invoke(transport));
                        if (isPeerWakeTransport(transportType)) {
                            String peerUuid = String.valueOf(uuidField.get(transport));
                            startPeerHansKeepAlive(transport, peerUuid, isClosed, sendBytes2);
                        }
                    } catch (Throwable error) {
                        Log.w(TAG, "DFS peer HANS keep-alive setup failed", error);
                    }
                }
                return result;
            });

            module.hook(sendBytes2).intercept(chain ->
                    interceptTransportSend(chain, chain.getThisObject()));
            module.hook(sendBytes3).intercept(chain ->
                    interceptTransportSend(chain, chain.getThisObject()));

            module.hook(closeMethod).intercept(chain -> {
                Object transport = chain.getThisObject();
                if (transport != null) {
                    stopPeerHansKeepAlive(transport, "closed");
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not install DFS peer HANS keep-alive", error);
        }
    }

    private static int resolveTransportType(Object peerAgent) {
        if (peerAgent == null) {
            return -1;
        }
        try {
            Object accessory = peerAgent.getClass().getMethod("getAccessory").invoke(peerAgent);
            if (accessory == null) {
                return -1;
            }
            Object value = accessory.getClass().getMethod("getTransportType").invoke(accessory);
            return value instanceof Integer ? (Integer) value : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static Object interceptTransportSend(
            io.github.libxposed.api.XposedInterface.Chain chain, Object transport) throws Throwable {
        if (transport == null || Boolean.TRUE.equals(sSendingPeerWake.get())) {
            return chain.proceed();
        }
        PeerWakeState state;
        synchronized (PEER_WAKE_LOCK) {
            state = sPeerWakeStates.get(transport);
        }
        if (state == null) {
            return chain.proceed();
        }
        synchronized (state.sendLock) {
            state.lastActivityMs = SystemClock.elapsedRealtime();
            try {
                return chain.proceed();
            } finally {
                state.lastActivityMs = SystemClock.elapsedRealtime();
            }
        }
    }

    private static void startPeerHansKeepAlive(
            Object transport, String peerUuid, Method isClosed, Method sendBytes2) {
        synchronized (PEER_WAKE_LOCK) {
            if (sPeerWakeStates.containsKey(transport)) {
                return;
            }
            if (sPeerWakeHandler == null) {
                HandlerThread thread = new HandlerThread("TabS9DfsPeerWake");
                thread.start();
                sPeerWakeHandler = new Handler(thread.getLooper());
            }
            PeerWakeState state = new PeerWakeState(peerUuid, SystemClock.elapsedRealtime());
            Runnable task = new Runnable() {
                @Override
                public void run() {
                    if (state.stopped) {
                        return;
                    }
                    long nextDelayMs = PEER_HANS_KEEPALIVE_INTERVAL_MS;
                    try {
                        if (Boolean.TRUE.equals(isClosed.invoke(transport))) {
                            stopPeerHansKeepAlive(transport, "isClosed");
                            return;
                        }
                        synchronized (state.sendLock) {
                            if (state.stopped || Boolean.TRUE.equals(isClosed.invoke(transport))) {
                                stopPeerHansKeepAlive(transport, "isClosed");
                                return;
                            }
                            long nowMs = SystemClock.elapsedRealtime();
                            long waitMs = computePeerWakeDelayMs(
                                    nowMs, state.lastActivityMs, PEER_HANS_KEEPALIVE_INTERVAL_MS);
                            if (waitMs == 0L) {
                                sSendingPeerWake.set(Boolean.TRUE);
                                try {
                                    sendBytes2.invoke(transport, PEER_WAKE_PAYLOAD, Boolean.FALSE);
                                } finally {
                                    sSendingPeerWake.remove();
                                }
                                state.lastActivityMs = SystemClock.elapsedRealtime();
                                nextDelayMs = PEER_HANS_KEEPALIVE_INTERVAL_MS;
                            } else {
                                nextDelayMs = waitMs;
                            }
                        }
                    } catch (Throwable error) {
                        Log.w(TAG, "DFS peer HANS keep-alive stopped on error for " + peerUuid, error);
                        stopPeerHansKeepAlive(transport, "error");
                        return;
                    }
                    synchronized (PEER_WAKE_LOCK) {
                        if (!state.stopped && sPeerWakeStates.get(transport) == state) {
                            sPeerWakeHandler.postDelayed(this, nextDelayMs);
                        }
                    }
                }
            };
            state.task = task;
            sPeerWakeStates.put(transport, state);
            Log.i(TAG, "DFS peer HANS keep-alive started for " + peerUuid
                    + " (interval=" + PEER_HANS_KEEPALIVE_INTERVAL_MS + "ms)");
            sPeerWakeHandler.postDelayed(task, PEER_HANS_KEEPALIVE_INTERVAL_MS);
        }
    }

    private static void stopPeerHansKeepAlive(Object transport, String reason) {
        synchronized (PEER_WAKE_LOCK) {
            PeerWakeState state = sPeerWakeStates.remove(transport);
            if (state == null) {
                return;
            }
            state.stopped = true;
            if (sPeerWakeHandler != null && state.task != null) {
                sPeerWakeHandler.removeCallbacks(state.task);
            }
            Log.i(TAG, "DFS peer HANS keep-alive stopped for " + state.peerUuid + " (" + reason + ")");
        }
    }
}

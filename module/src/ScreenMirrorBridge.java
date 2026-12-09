package local.tabs9.opluscompat;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-polling bridge inside com.oplus.padconnect that synchronizes OPPO Phone Screen Mirroring
 * state with ScreenMirrorTileService and handles start/stop toggle commands from One UI Quick Settings.
 */
final class ScreenMirrorBridge {
    private static final String TAG = "TabS9MirrorBridge";
    private static final String PERM_CONNECTIVITY = "com.oplus.permission.safe.CONNECTIVITY";
    private static final ScreenMirrorBridge INSTANCE = new ScreenMirrorBridge();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean receiverRegistered = new AtomicBoolean();
    private volatile Context appContext;
    private volatile ClassLoader appClassLoader;

    private final AtomicLong queryGeneration = new AtomicLong();
    private volatile Phone phone;
    // Only read or written by receivers and completions on the main looper.
    private String pendingStartId;

    private static final class Phone {
        final String id, name;
        final boolean bluetooth, p2p;

        Phone(String id, String name, List<?> types) {
            this.id = id;
            this.name = name;
            boolean bt = false, wifiDirect = false;
            if (types != null) {
                for (Object type : types) {
                    String transport = ((Enum<?>) type).name();
                    bt |= transport.equals("SPP") || transport.equals("SPP_INSECURE") || transport.equals("GATT");
                    wifiDirect |= transport.equals("P2P");
                }
            }
            bluetooth = bt;
            p2p = wifiDirect;
        }
    }

    private ScreenMirrorBridge() {}

    static ScreenMirrorBridge getInstance() {
        return INSTANCE;
    }

    void installInPadConnect(LinkerCompat module, ClassLoader loader) {
        this.appClassLoader = loader;
        hookPadConnectStartup(module, loader);
        hookGlobalMirrorState(module, loader);
        Log.i(TAG, "Installed ScreenMirrorBridge in com.oplus.padconnect");
    }

    private void hookPadConnectStartup(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> appClass = Class.forName("com.oplus.padconnect.PadConnectApplication", false, loader);
            Field ctxField = HookLookup.findField(appClass, "f", Context.class, true);
            module.hook(appClass.getDeclaredMethod("onCreate")).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    Context ctx = (Context) ctxField.get(null);
                    if (ctx == null) ctx = (Context) chain.getThisObject();
                    initContext(ctx);
                } catch (Throwable error) {
                    Log.w(TAG, "Failed to init ScreenMirrorBridge from PadConnectApplication", error);
                }
                return res;
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook PadConnectApplication.onCreate for ScreenMirrorBridge", error);
        }
    }

    private void hookGlobalMirrorState(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> globalCls = Class.forName("com.oplus.sdp.ub.u", false, loader);
            // u.m(int): castStates (0=idle, 1=starting, 2=mirroring, 3=stopping)
            // u.Y(int): senselessConnectStates (2=BT connected)
            // u.M(boolean): p2pConnected
            Method setCastState = globalCls.getDeclaredMethod("m", int.class);
            Method setConnectState = globalCls.getDeclaredMethod("Y", int.class);
            Method setP2pState = globalCls.getDeclaredMethod("M", boolean.class);
            module.hook(setCastState).intercept(chain -> {
                Object res = chain.proceed();
                publishMirrorState();
                if (readCastState() == 0) VirtualCommBridge.getInstance().onCastIdle();
                return res;
            });
            module.hook(setConnectState).intercept(chain -> {
                Object res = chain.proceed();
                refreshConnectionAsync();
                return res;
            });
            module.hook(setP2pState).intercept(chain -> {
                Object res = chain.proceed();
                refreshConnectionAsync();
                return res;
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook com.oplus.sdp.ub.u mirror state setters", error);
        }
    }

    private void initContext(Context ctx) {
        if (ctx == null) return;
        appContext = ctx.getApplicationContext();
        ensureTileCommandReceiver(appContext);
        publishMirrorState();
        refreshConnectionAsync();
    }

    void refreshConnectionAsync() {
        long generation = queryGeneration.incrementAndGet();
        ClassLoader cl = appClassLoader;
        if (cl == null) return;
        try {
            Class<?> service = Class.forName(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.ConnectionService", false, cl);
            Object client = service.getMethod("create").invoke(null);
            CompletableFuture<?> query = (CompletableFuture<?>) service.getMethod("getAvailableDevices").invoke(client);
            query.whenComplete((result, error) -> mainHandler.post(() ->
                    finishQuery(generation, result instanceof List ? (List<?>) result : null, error, cl)));
        } catch (Throwable error) {
            mainHandler.post(() -> finishQuery(generation, null, error, cl));
        }
    }

    private void finishQuery(long generation, List<?> devices, Throwable error, ClassLoader cl) {
        if (generation != queryGeneration.get()) return;
        Phone selected = null;
        try {
            if (error != null) throw error;
            if (devices != null) selected = selectPhone(devices, cl);
        } catch (Throwable failure) {
            Log.w(TAG, "Could not refresh connected phone", failure);
        }
        if (generation != queryGeneration.get()) return;
        phone = selected;
        String expected = pendingStartId;
        pendingStartId = null;
        publishMirrorState();
        if (selected != null && selected.id.equals(expected)) handleToggleMirror(true, selected);
    }

    private Phone selectPhone(List<?> devices, ClassLoader cl) throws ReflectiveOperationException {
        Object device = selectConnectedPhone(devices, cl);
        if (device == null) return null;
        Class<?> type = device.getClass();
        String id = (String) type.getMethod("getProtocolDeviceId").invoke(device);
        String name = (String) type.getMethod("getDisplayName").invoke(device);
        List<?> types = (List<?>) type.getMethod("getConnectedTypes").invoke(device);
        return new Phone(id, name == null ? "" : name, types);
    }

    static Object selectConnectedPhone(List<?> devices, ClassLoader cl) throws ReflectiveOperationException {
        Class<?> global = Class.forName("com.oplus.sdp.ub.u", false, cl);
        Object stockId = global.getField("l").get(null);
        Object candidate = null;
        int connectedCount = 0;
        for (Object device : devices) {
            if (device == null) continue;
            Class<?> type = device.getClass();
            Enum<?> kind = (Enum<?>) type.getMethod("getDeviceType").invoke(device);
            Enum<?> state = (Enum<?>) type.getMethod("getDeviceState").invoke(device);
            if (kind == null || state == null
                    || !kind.name().equals("PHONE") || !state.name().equals("CONNECTED")) continue;
            String id = (String) type.getMethod("getProtocolDeviceId").invoke(device);
            if (id == null || id.isEmpty()) continue;
            candidate = device;
            if (id.equals(stockId)) return candidate;
            connectedCount++;
        }
        return connectedCount == 1 ? candidate : null;
    }

    private void ensureTileCommandReceiver(Context ctx) {
        if (!receiverRegistered.compareAndSet(false, true)) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(ScreenMirrorTileService.ACTION_MIRROR_TOGGLE);
            filter.addAction(ScreenMirrorTileService.ACTION_MIRROR_SYNC_REQ);
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (ScreenMirrorTileService.ACTION_MIRROR_SYNC_REQ.equals(action)) {
                        publishMirrorState();
                        refreshConnectionAsync();
                        return;
                    }
                    if (ScreenMirrorTileService.ACTION_MIRROR_TOGGLE.equals(action)) {
                        boolean currentMirror = readCastState() == 1 || readCastState() == 2;
                        boolean target = intent.hasExtra(ScreenMirrorTileService.EXTRA_ENABLE)
                                ? intent.getBooleanExtra(ScreenMirrorTileService.EXTRA_ENABLE, !currentMirror)
                                : !currentMirror;
                        pendingStartId = target ? intent.getStringExtra(ScreenMirrorTileService.EXTRA_PEER_ID) : null;
                        if (target) {
                            refreshConnectionAsync();
                        } else {
                            handleToggleMirror(false, null);
                        }
                    }
                }
            }, filter, PERM_CONNECTIVITY, null, Context.RECEIVER_EXPORTED);
        } catch (Throwable error) {
            receiverRegistered.set(false);
            Log.w(TAG, "Could not register ScreenMirror QS tile receiver", error);
        }
    }

    private void handleToggleMirror(boolean enable, Phone selected) {
        Context ctx = appContext;
        ClassLoader cl = appClassLoader;
        if (ctx == null || cl == null) return;
        try {
            int castState = readCastState();
            boolean mirroring = castState == 1 || castState == 2;
            if (enable) {
                KeyguardManager lock = ctx.getSystemService(KeyguardManager.class);
                if (lock == null || lock.isDeviceLocked()) {
                    publishMirrorState();
                    return;
                }
                if (mirroring) {
                    publishMirrorState();
                    return;
                }
                Class<?> castUtil = Class.forName("com.oplus.sdp.ub.b", false, cl);
                Class<?> synergySvc = Class.forName("com.oplus.padconnect.service.SynergyService", false, cl);
                // Populate the donor's cold-start fields only for the freshly verified target.
                Class<?> global = Class.forName("com.oplus.sdp.ub.u", false, cl);
                global.getField("l").set(null, selected.id);
                global.getField("j").set(null, selected.name);
                global.getField("u").setInt(null, selected.bluetooth ? 2 : 0);
                global.getField("q").setBoolean(null, selected.p2p);
                boolean isRelay = synergySvc.getField("o0").getBoolean(null);
                Log.i(TAG, "Starting Screen Mirroring from QS tile (isRelay=" + isRelay + ")");
                if (isRelay) {
                    castUtil.getMethod("d").invoke(null);
                } else {
                    castUtil.getMethod("b", boolean.class).invoke(null, Boolean.FALSE);
                }
            } else {
                if (!mirroring) {
                    publishMirrorState();
                    return;
                }
                Log.i(TAG, "Stopping Screen Mirroring from QS tile");
                Class<?> castUtil = Class.forName("com.oplus.sdp.ub.b", false, cl);
                Class<?> settingsUtil = Class.forName("com.oplus.sdp.sb.b", false, cl);
                castUtil.getMethod("g", Context.class).invoke(null, ctx);
                settingsUtil.getMethod("o", Context.class, int.class).invoke(null, ctx, 0);
                settingsUtil.getMethod("p", Context.class, int.class).invoke(null, ctx, 0);
            }
        } catch (Throwable error) {
            Log.w(TAG, "handleToggleMirror(" + enable + ") failed", error);
        }
        publishMirrorState();
    }

    private int readCastState() {
        ClassLoader cl = appClassLoader;
        if (cl == null) return 0;
        try {
            Class<?> globalCls = Class.forName("com.oplus.sdp.ub.u", false, cl);
            return globalCls.getField("d").getInt(null);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void publishMirrorState() {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            Phone selected = phone;
            boolean connected = selected != null;
            int castState = readCastState();
            boolean mirroring = castState == 1 || castState == 2;
            String peerName = connected ? selected.name : "";
            Intent state = new Intent(ScreenMirrorTileService.ACTION_MIRROR_STATE);
            state.setComponent(new ComponentName(
                    "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataControlReceiver"));
            state.putExtra(ScreenMirrorTileService.EXTRA_CONNECTED, connected);
            state.putExtra(ScreenMirrorTileService.EXTRA_MIRRORING, mirroring);
            state.putExtra(ScreenMirrorTileService.EXTRA_CAST_STATE, castState);
            state.putExtra(ScreenMirrorTileService.EXTRA_PEER_NAME, peerName);
            state.putExtra(ScreenMirrorTileService.EXTRA_PEER_ID, connected ? selected.id : "");
            ctx.sendBroadcast(state);
        } catch (Throwable error) {
            Log.w(TAG, "Could not publish mirror state to ScreenMirrorTileService", error);
        }
    }
}

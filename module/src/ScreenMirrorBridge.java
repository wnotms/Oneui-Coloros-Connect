package local.tabs9.opluscompat;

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
            Field ctxField = appClass.getField("f");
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
                return res;
            });
            module.hook(setConnectState).intercept(chain -> {
                Object res = chain.proceed();
                publishMirrorState();
                return res;
            });
            module.hook(setP2pState).intercept(chain -> {
                Object res = chain.proceed();
                publishMirrorState();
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
        refreshConnectionAsync(null);
    }

    void refreshConnectionAsync() {
        refreshConnectionAsync(null);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void refreshConnectionAsync(Runnable afterHydrate) {
        ClassLoader cl = appClassLoader;
        if (cl == null) {
            if (afterHydrate != null) mainHandler.post(afterHydrate);
            return;
        }
        try {
            Class<?> connSvcCls = Class.forName(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.ConnectionService", false, cl);
            Object connSvc = connSvcCls.getMethod("create").invoke(null);
            CompletableFuture<?> fut = (CompletableFuture<?>) connSvcCls.getMethod("getAvailableDevices").invoke(connSvc);
            fut.thenAccept(obj -> mainHandler.post(() -> {
                if (obj instanceof List) {
                    hydrateConnectedPhone((List<?>) obj, cl);
                }
                publishMirrorState();
                if (afterHydrate != null) afterHydrate.run();
            })).exceptionally(err -> {
                mainHandler.post(() -> {
                    publishMirrorState();
                    if (afterHydrate != null) afterHydrate.run();
                });
                return null;
            });
        } catch (Throwable error) {
            Log.w(TAG, "refreshConnectionAsync failed", error);
            if (afterHydrate != null) mainHandler.post(afterHydrate);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void hydrateConnectedPhone(List<?> devices, ClassLoader cl) {
        try {
            Class<?> devTypeCls = Class.forName("com.oplus.pantaconnect.sdk.DeviceType", false, cl);
            Object phoneEnum = Enum.valueOf((Class<Enum>) devTypeCls, "PHONE");
            Class<?> devStateCls = Class.forName(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.DeviceState", false, cl);
            Object connEnum = Enum.valueOf((Class<Enum>) devStateCls, "CONNECTED");
            Object phone = null;
            for (Object d : devices) {
                if (d == null) continue;
                Object type = d.getClass().getMethod("getDeviceType").invoke(d);
                Object state = d.getClass().getMethod("getDeviceState").invoke(d);
                if (phoneEnum.equals(type) && connEnum.equals(state)) {
                    phone = d;
                    break;
                }
            }
            if (phone == null) return;
            Class<?> globalCls = Class.forName("com.oplus.sdp.ub.u", false, cl);
            int curBt = globalCls.getField("u").getInt(null);
            if (curBt != 2) {
                globalCls.getField("u").setInt(null, 2);
            }
            Object nameObj = phone.getClass().getMethod("getDisplayName").invoke(phone);
            if (nameObj instanceof String && !((String) nameObj).isEmpty()) {
                globalCls.getField("j").set(null, nameObj);
            }
            Object dvdObj = phone.getClass().getMethod("getProtocolDeviceId").invoke(phone);
            if (dvdObj instanceof String && !((String) dvdObj).isEmpty()) {
                Object curDvd = globalCls.getField("l").get(null);
                if (!(curDvd instanceof String) || ((String) curDvd).isEmpty()) {
                    globalCls.getField("l").set(null, dvdObj);
                }
            }
            List<?> types = (List<?>) phone.getClass().getMethod("getConnectedTypes").invoke(phone);
            if (types != null) {
                Class<?> connTypeCls = Class.forName("com.oplus.pantaconnect.sdk.connection.ConnectionType", false, cl);
                Object p2pEnum = Enum.valueOf((Class<Enum>) connTypeCls, "P2P");
                if (types.contains(p2pEnum)) {
                    globalCls.getField("q").setBoolean(null, true);
                }
            }
            Log.i(TAG, "Hydrated connected phone from ConnectionService: name=" + nameObj);
        } catch (Throwable error) {
            Log.w(TAG, "hydrateConnectedPhone failed", error);
        }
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
                        if (!isPhoneConnected()) {
                            refreshConnectionAsync(null);
                        }
                        return;
                    }
                    if (ScreenMirrorTileService.ACTION_MIRROR_TOGGLE.equals(action)) {
                        boolean currentMirror = readCastState() == 1 || readCastState() == 2;
                        boolean target = intent.hasExtra(ScreenMirrorTileService.EXTRA_ENABLE)
                                ? intent.getBooleanExtra(ScreenMirrorTileService.EXTRA_ENABLE, !currentMirror)
                                : !currentMirror;
                        if (target && !isPhoneConnected()) {
                            refreshConnectionAsync(() -> handleToggleMirror(true));
                        } else {
                            handleToggleMirror(target);
                        }
                    }
                }
            }, filter, PERM_CONNECTIVITY, null, Context.RECEIVER_EXPORTED);
        } catch (Throwable error) {
            receiverRegistered.set(false);
            Log.w(TAG, "Could not register ScreenMirror QS tile receiver", error);
        }
    }

    private void handleToggleMirror(boolean enable) {
        mainHandler.post(() -> {
            Context ctx = appContext;
            ClassLoader cl = appClassLoader;
            if (ctx == null || cl == null) return;
            try {
                boolean connected = isPhoneConnected();
                int castState = readCastState();
                boolean mirroring = castState == 1 || castState == 2;
                if (enable) {
                    if (!connected) {
                        Log.i(TAG, "QS tile mirror ON ignored: no phone connected");
                        publishMirrorState();
                        return;
                    }
                    if (mirroring) {
                        publishMirrorState();
                        return;
                    }
                    Class<?> castUtil = Class.forName("com.oplus.sdp.ub.b", false, cl);
                    Class<?> synergySvc = Class.forName("com.oplus.padconnect.service.SynergyService", false, cl);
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
        });
    }

    private boolean isPhoneConnected() {
        ClassLoader cl = appClassLoader;
        if (cl == null) return false;
        try {
            Class<?> globalCls = Class.forName("com.oplus.sdp.ub.u", false, cl);
            int btState = globalCls.getField("u").getInt(null);
            boolean p2p = globalCls.getField("q").getBoolean(null);
            return btState == 2 || p2p;
        } catch (Throwable ignored) {
            return false;
        }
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

    private String readPeerName() {
        ClassLoader cl = appClassLoader;
        if (cl == null) return "";
        try {
            Class<?> globalCls = Class.forName("com.oplus.sdp.ub.u", false, cl);
            Object name = globalCls.getField("j").get(null);
            return name instanceof String ? (String) name : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void publishMirrorState() {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            boolean connected = isPhoneConnected();
            int castState = readCastState();
            boolean mirroring = castState == 1 || castState == 2;
            String peerName = connected ? readPeerName() : "";
            Intent state = new Intent(ScreenMirrorTileService.ACTION_MIRROR_STATE);
            state.setComponent(new ComponentName(
                    "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataControlReceiver"));
            state.putExtra(ScreenMirrorTileService.EXTRA_CONNECTED, connected);
            state.putExtra(ScreenMirrorTileService.EXTRA_MIRRORING, mirroring);
            state.putExtra(ScreenMirrorTileService.EXTRA_CAST_STATE, castState);
            state.putExtra(ScreenMirrorTileService.EXTRA_PEER_NAME, peerName);
            ctx.sendBroadcast(state);
        } catch (Throwable error) {
            Log.w(TAG, "Could not publish mirror state to ScreenMirrorTileService", error);
        }
    }
}

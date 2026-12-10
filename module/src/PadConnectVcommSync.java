package local.tabs9.opluscompat;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Synchronizes Communication Sharing state between VirtualCommBridge, PadConnect's
 * Settings.Global / DataBus / device-card UI, and One UI Quick Settings (CommShareTileService).
 */
final class PadConnectVcommSync {
    private static final String TAG = "TabS9VComm";
    static final String KEY_SIM_LOAD = "VCOMM_SIM_LOAD_STATE";
    static final String KEY_SHARE_NET_SHORTCUT = "VCOMM_SHARE_NETWORK_SHORTCUT";

    interface Host {
        Context getAppContext();
        ClassLoader getAppClassLoader();
        boolean isOafConnected();
        boolean isReadyForSharing();
        boolean isShareNetEnabled();
        boolean isP2pActive();
        void onUserToggleShareNetwork(boolean enabled, boolean fromForegroundUi);
        void triggerConnectSoon(long delayMs);
        void refreshScreenState();
    }

    private final Host host;
    private final Handler worker;
    private final AtomicBoolean tileReceiverRegistered = new AtomicBoolean();
    private volatile boolean lastPublishedSimLoad;
    private Runnable pendingUseNetStatusPublish;

    PadConnectVcommSync(Host host, Handler worker) {
        this.host = host;
        this.worker = worker;
    }

    void hookPadConnectVirtualCommApis(LinkerCompat module, ClassLoader loader)
            throws ReflectiveOperationException {
        // Keep SystemUtils.h() false because it gates the separate com.oplus.wirelesssettings
        // settings activity which does not exist on Samsung One UI.
        Class<?> systemUtils = Class.forName("com.oplus.sdp.ub.i0", false, loader);
        Method isVcommSettingsSupported = HookLookup.findDeclaredMethod(
                systemUtils, "h", boolean.class, Context.class);
        module.hook(isVcommSettingsSupported).intercept(chain -> false);

        // Enable OplusTelephonyManager.isVirtualCommSupport() so PadConnect's device card
        // renders the "Use Phone Network" button once VCOMM_SIM_LOAD_STATE == 1.
        Class<?> telephony = Class.forName("android.telephony.OplusTelephonyManager", false, loader);
        Class<?> callback = Class.forName("android.telephony.TelephonyCallbackExt", false, loader);
        module.hookClassInitializer(telephony).intercept(chain -> null);
        module.hook(telephony.getDeclaredConstructor(Context.class)).intercept(chain -> null);
        module.hook(telephony.getDeclaredMethod("isVirtualCommSupport")).intercept(chain -> true);
        module.hook(telephony.getDeclaredMethod("getVirtualCommState")).intercept(chain -> null);
        module.hook(telephony.getDeclaredMethod("registerTelephonyCallbackExt", int.class, Executor.class, callback))
                .intercept(chain -> false);
        module.hook(telephony.getDeclaredMethod("unregisterTelephonyCallbackExt", int.class, callback))
                .intercept(chain -> false);
    }

    void hookSettingsGlobalForVcomm(LinkerCompat module) throws ReflectiveOperationException {
        Method getIntDef = Settings.Global.class.getMethod(
                "getInt", ContentResolver.class, String.class, int.class);
        module.hook(getIntDef).intercept(chain -> {
            String key = (String) chain.getArg(1);
            if (KEY_SIM_LOAD.equals(key)) {
                return host.isReadyForSharing() ? 1 : 0;
            }
            if (KEY_SHARE_NET_SHORTCUT.equals(key)) {
                return host.isShareNetEnabled() ? 1 : 0;
            }
            return chain.proceed();
        });

        Method putInt = Settings.Global.class.getMethod(
                "putInt", ContentResolver.class, String.class, int.class);
        module.hook(putInt).intercept(chain -> {
            String key = (String) chain.getArg(1);
            if (!KEY_SHARE_NET_SHORTCUT.equals(key) && !KEY_SIM_LOAD.equals(key)) {
                return chain.proceed();
            }
            int val = (int) chain.getArg(2);
            if (KEY_SHARE_NET_SHORTCUT.equals(key)) {
                host.onUserToggleShareNetwork(val == 1, true);
            }
            return true;
        });
    }

    void ensureTileCommandReceiver(Context ctx) {
        if (!tileReceiverRegistered.compareAndSet(false, true)) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(CommShareTileService.ACTION_VCOMM_TOGGLE);
            filter.addAction(CommShareTileService.ACTION_VCOMM_SYNC_REQ);
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (CommShareTileService.ACTION_VCOMM_SYNC_REQ.equals(action)) {
                        host.refreshScreenState();
                        publishTileState();
                        return;
                    }
                    if (CommShareTileService.ACTION_VCOMM_TOGGLE.equals(action)) {
                        boolean target = intent.hasExtra(CommShareTileService.EXTRA_ENABLE)
                                ? intent.getBooleanExtra(CommShareTileService.EXTRA_ENABLE, !host.isShareNetEnabled())
                                : !host.isShareNetEnabled();
                        if (target && !host.isReadyForSharing()) {
                            Log.i(TAG, "QS tile toggle ON ignored: phone not ready for Communication Sharing");
                            if (!host.isOafConnected()) host.triggerConnectSoon(100L);
                            publishTileState();
                            return;
                        }
                        host.onUserToggleShareNetwork(target, false);
                        notifyDeviceCardUpdate();
                    }
                }
            }, filter, "com.oplus.permission.safe.CONNECTIVITY", null, Context.RECEIVER_EXPORTED);
        } catch (Throwable error) {
            tileReceiverRegistered.set(false);
            Log.w(TAG, "Could not register QS tile command receiver", error);
        }
    }

    void publishTileState() {
        Context ctx = host.getAppContext();
        if (ctx == null) return;
        try {
            Intent state = new Intent(CommShareTileService.ACTION_VCOMM_STATE);
            state.setComponent(new ComponentName(
                    "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataControlReceiver"));
            state.putExtra(CommShareTileService.EXTRA_OAF_CONNECTED, host.isOafConnected());
            state.putExtra(CommShareTileService.EXTRA_READY, host.isReadyForSharing());
            state.putExtra(CommShareTileService.EXTRA_SHARING, host.isShareNetEnabled());
            state.putExtra(CommShareTileService.EXTRA_P2P, host.isP2pActive());
            ctx.sendBroadcast(state);
        } catch (Throwable error) {
            Log.w(TAG, "Could not publish VirtualComm state to QS tile", error);
        }
    }

    void syncUseNetStatus(boolean enabled) {
        // Mirror stock SettingsObserver (com.oplus.sdp.ub.f0) behavior for VCOMM_SHARE_NETWORK_SHORTCUT:
        // update PadConnect card UI and publish PadUsePhoneNetStatus to the paired phone via DataBus.
        sendPadConnectLocalBroadcast("bd_update_device_card_use_net");
        String value = enabled ? "1" : "0";
        worker.post(() -> {
            if (pendingUseNetStatusPublish != null) {
                worker.removeCallbacks(pendingUseNetStatusPublish);
            }
            pendingUseNetStatusPublish = () -> publishPadConnectDataBus("i", value);
            worker.postDelayed(pendingUseNetStatusPublish, 50L);
        });
    }

    void syncSimLoadState() {
        boolean simLoad = host.isReadyForSharing();
        if (simLoad == lastPublishedSimLoad) return;
        lastPublishedSimLoad = simLoad;
        sendPadConnectLocalBroadcast("use_net_enable_status");
        publishPadConnectDataBus("h", simLoad ? "1" : "0");
    }

    void notifyDeviceCardUpdate() {
        sendPadConnectLocalBroadcast("bd_update_device");
    }

    private void sendPadConnectLocalBroadcast(String action) {
        Context ctx = host.getAppContext();
        ClassLoader cl = host.getAppClassLoader();
        if (ctx == null || cl == null || action == null) return;
        try {
            Class<?> lbm = Class.forName("com.oplus.sdp.g1.a", false, cl);
            Method getInstance = HookLookup.findMethod(lbm, "a", lbm, Context.class);
            Method send = HookLookup.findMethod(lbm, "c", boolean.class, Intent.class);
            Object inst = getInstance.invoke(null, ctx);
            if (inst != null) {
                send.invoke(inst, new Intent(action));
            }
        } catch (Throwable ignored) {}
    }

    private void publishPadConnectDataBus(String methodName, String value) {
        ClassLoader cl = host.getAppClassLoader();
        if (cl == null) return;
        try {
            Class<?> pubCls = Class.forName("com.oplus.sdp.ra.p", false, cl);
            Method getInst = HookLookup.findSingletonGetter(pubCls, "e");
            Object pub = getInst.invoke(null);
            if (pub != null) {
                pubCls.getMethod(methodName, String.class).invoke(pub, value);
                Log.i(TAG, "Published PadConnect DataBus " + methodName + "(" + value + ")");
            }
        } catch (Throwable error) {
            Log.w(TAG, "Failed to publish PadConnect DataBus " + methodName + "(" + value + ")", error);
        }
    }
}

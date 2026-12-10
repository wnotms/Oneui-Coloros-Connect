package local.tabs9.opluscompat;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Bridges ColorOS Dock App Relay cues in com.oplus.linker to a standard Android
 * notification on Samsung One UI 7, where com.android.launcher.OplusFavoritesProvider
 * does not exist. Tapping the notification fires the donor's own SynergyCoreService
 * click Intent (Data Relay DeepLink or Cast Relay single-app window).
 */
final class AppRelayBridge {
    private static final String TAG = "TabS9Oplus";
    private static final String LAUNCHER_AUTHORITY = "com.android.launcher.OplusFavoritesProvider";
    private static final String UPDATE_DOCK_METHOD = "update_docker_extra_item";
    private static final String CHANNEL_ID = "tabs9_app_relay";
    private static final int NOTIFY_ID = 0x52454C;

    // Pure-ASCII Unicode escapes to remain independent of host javac locale:
    // "\u5e94\u7528\u63a5\u529b" = App Relay
    private static final String LABEL_APP_RELAY = "\u5e94\u7528\u63a5\u529b";
    // "\u6765\u81ea " = From
    private static final String LABEL_FROM_PREFIX = "\u6765\u81ea ";
    // "\u70b9\u51fb\u7ee7\u7eed\u4f7f\u7528 " = Tap to continue using
    private static final String LABEL_TAP_CONTINUE = "\u70b9\u51fb\u7ee7\u7eed\u4f7f\u7528 ";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean prefObserverRegistered = new AtomicBoolean();
    private final AtomicBoolean channelCreated = new AtomicBoolean();

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        installDockInterceptor(module);
        adaptLinkerWhiteList(module, loader);
        adaptRelayAbilityAndTablet(module, loader);
        adaptAbilityAppIdLookup(module, loader);
        adaptLauncherUriPermission(module);
        adaptPeerAppRelayReceiver(module, loader);
        adaptOnetDbsRelayShortCircuit(module, loader);
        adaptAppManagerProviderStubs(module, loader);
        Log.i(TAG, "Installed the App Relay notification bridge in com.oplus.linker");
    }

    /**
     * Captures Notice_AppRelay updates delivered directly to com.oplus.linker via
     * DataBusSubscriberBroadcastReceiver (e.g. Oplus_MacConnect / Oplus_LinkerConnect)
     * and immediately dismisses any active App Relay notification when disabled on the phone.
     */
    private void adaptPeerAppRelayReceiver(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> receiver = Class.forName(
                    "com.oplus.linker.synergy.bus.databus.DataBusSubscriberBroadcastReceiver", false, loader);
            module.hook(receiver.getDeclaredMethod("onReceive", Context.class, Intent.class))
                    .intercept(chain -> {
                        Context ctx = (Context) chain.getArg(0);
                        Intent intent = (Intent) chain.getArg(1);
                        if (ctx != null && intent != null
                                && "com.oplus.onet.DBS_STATIC_SUBSCRIBER".equals(intent.getAction())
                                && "state_msg_received".equals(intent.getStringExtra("key_broadcast_event"))) {
                            Bundle bundle = intent.getBundleExtra("key_broadcast_bundle");
                            String payload = bundle != null ? bundle.getString("key_msg_payload") : null;
                            Boolean enabled = CompatPrefs.extractPeerAppRelayFromPayload(payload);
                            if (enabled != null) {
                                CompatPrefs.setPeerAppRelayEnabled(ctx, enabled);
                                if (!enabled) {
                                    NotificationManager nm = (NotificationManager) ctx
                                            .getSystemService(Context.NOTIFICATION_SERVICE);
                                    if (nm != null) nm.cancel(NOTIFY_ID);
                                }
                                Log.i(TAG, "Synced peer Notice_AppRelay=" + enabled
                                        + " in com.oplus.linker");
                            }
                        }
                        return chain.proceed();
                    });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook DataBusSubscriberBroadcastReceiver for peer Notice_AppRelay", error);
        }
    }

    /**
     * When App Relay is disabled on either the tablet (WebUI switch) or the paired phone
     * (Notice_AppRelay=false), drop incoming Oplus_HeySynergy_ApplicationRelay_00 DBS broadcasts
     * before ONetDbsReceiver Base64-decodes icons and dispatches RelayEventReadRunnable, saving
     * ~90% of com.oplus.linker's background CPU without touching any other DBS topic.
     */
    private void adaptOnetDbsRelayShortCircuit(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> receiver = Class.forName(
                    "com.oplus.synergy.broadcastreceiver.ONetDbsReceiver", false, loader);
            module.hook(receiver.getDeclaredMethod("onReceive", Context.class, Intent.class))
                    .intercept(chain -> {
                        Context ctx = (Context) chain.getArg(0);
                        Intent intent = (Intent) chain.getArg(1);
                        if (ctx != null && intent != null
                                && "com.oplus.onet.DBS_STATIC_SUBSCRIBER".equals(intent.getAction())
                                && "state_msg_received".equals(intent.getStringExtra("key_broadcast_event"))) {
                            Bundle bundle = intent.getBundleExtra("key_broadcast_bundle");
                            String topic = bundle != null ? bundle.getString("key_topic_name") : null;
                            if ("Oplus_HeySynergy_ApplicationRelay_00".equals(topic)
                                    && (!CompatPrefs.isAppRelayNotificationEnabled(ctx)
                                            || !CompatPrefs.isPeerAppRelayEnabled(ctx))) {
                                return null;
                            }
                        }
                        return chain.proceed();
                    });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook ONetDbsReceiver for disabled App Relay short-circuit", error);
        }
    }

    /**
     * Stubs ColorOS-only com.oplus.appmanager.provider.db lookups so com.oplus.linker never burns
     * Binder IPCs and SecurityException stack traces on every App Relay event on One UI.
     */
    private void adaptAppManagerProviderStubs(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> util1 = Class.forName("com.oplus.synergy.utils.AppManagerProviderUtils", false, loader);
            module.hook(util1.getDeclaredMethod("getStartstate", Context.class, String.class))
                    .intercept(chain -> Integer.valueOf(-1));
            module.hook(util1.getDeclaredMethod("put", Context.class, String.class, int.class))
                    .intercept(chain -> null);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not stub synergy AppManagerProviderUtils", error);
        }
        try {
            Class<?> util2 = Class.forName(
                    "com.oplus.linker.synergy.common.utils.AppManagerProviderUtils", false, loader);
            module.hook(util2.getDeclaredMethod("put", Context.class, String.class, int.class))
                    .intercept(chain -> null);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not stub linker AppManagerProviderUtils", error);
        }
    }

    /**
     * 1. RelayUtils.checkLocalAbility() queries AbilityClientsImpl which crashes with
     *    ArrayIndexOutOfBoundsException on One UI when AppIpc returns an empty result.
     * 2. FeatureConfigUtil.isTabletDevice() checks oplus.hardware.type.tablet; when false,
     *    DockInteraction.needIgnoreUpdateUi() drops every Cast Relay cue.
     */
    private void adaptRelayAbilityAndTablet(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> relayUtils = Class.forName("com.oplus.synergy.utils.RelayUtils", false, loader);
            module.hook(relayUtils.getDeclaredMethod("checkLocalAbility", String.class))
                    .intercept(chain -> {
                        try {
                            return chain.proceed();
                        } catch (Throwable error) {
                            Log.d(TAG, "RelayUtils.checkLocalAbility unavailable for "
                                    + chain.getArg(0) + ", defaulting to false");
                            return false;
                        }
                    });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook RelayUtils.checkLocalAbility", error);
        }

        try {
            Class<?> featureUtil = Class.forName("com.oplus.synergy.utils.FeatureConfigUtil", false, loader);
            module.hook(featureUtil.getDeclaredMethod("isTabletDevice"))
                    .intercept(chain -> true);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook FeatureConfigUtil.isTabletDevice", error);
        }
    }

    /**
     * RelayManagerUtil.refactorDataInfo() calls Ability.create().getAppIdByPackageName(pkg).get()
     * with no timeout on CommonDispatcher's single worker thread (pool-7-thread-1). On One UI,
     * the lookup for com.oplus.linker never completes, permanently freezing all subsequent App
     * Relay notifications after the first tap. Return 503 immediately for com.oplus.linker /
     * com.oplus.synergy and cap all other lookups at 500ms.
     */
    @SuppressWarnings("unchecked")
    private void adaptAbilityAppIdLookup(LinkerCompat module, ClassLoader loader) {
        String[] candidates = new String[]{
                "com.oplus.pantaconnect.sdk.connectionservice.ability.AbilityImpl",
                "com.oplus.pantaconnect.sdk.connectionservice.ability.AbilityClientsImpl"
        };
        for (String clsName : candidates) {
            try {
                Class<?> cls = Class.forName(clsName, false, loader);
                Method m = cls.getDeclaredMethod("getAppIdByPackageName", String.class);
                if (!CompletableFuture.class.isAssignableFrom(m.getReturnType())) continue;
                module.hook(m).intercept(chain -> {
                    String pkg = (String) chain.getArg(0);
                    if ("com.oplus.linker".equals(pkg) || "com.oplus.synergy".equals(pkg)) {
                        return CompletableFuture.completedFuture(Integer.valueOf(503));
                    }
                    CompletableFuture<?> orig = (CompletableFuture<?>) chain.proceed();
                    if (orig == null) {
                        return CompletableFuture.completedFuture(Integer.valueOf(-1));
                    }
                    CompletableFuture<Integer> guarded = new CompletableFuture<>();
                    orig.whenComplete((val, err) -> {
                        if (err == null && val instanceof Integer) {
                            guarded.complete((Integer) val);
                        } else {
                            guarded.complete(Integer.valueOf(-1));
                        }
                    });
                    mainHandler.postDelayed(() -> guarded.complete(Integer.valueOf(-1)), 500L);
                    return guarded;
                });
                Log.i(TAG, "Guarded " + clsName + ".getAppIdByPackageName against indefinite hang");
            } catch (ReflectiveOperationException ignored) {}
        }
    }

    /**
     * DockInteraction grants/revokes FileProvider URI permission to com.android.launcher,
     * which does not exist on Samsung One UI (com.sec.android.app.launcher).
     */
    private void adaptLauncherUriPermission(LinkerCompat module) {
        try {
            Method grant = ContextWrapper.class.getMethod("grantUriPermission", String.class, Uri.class, int.class);
            module.hook(grant).intercept(chain -> {
                if ("com.android.launcher".equals(chain.getArg(0))) return null;
                return chain.proceed();
            });
            Method revoke = ContextWrapper.class.getMethod("revokeUriPermission", String.class, Uri.class, int.class);
            module.hook(revoke).intercept(chain -> {
                if ("com.android.launcher".equals(chain.getArg(0))) return null;
                return chain.proceed();
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook launcher URI permission helpers", error);
        }
    }

    private void installDockInterceptor(LinkerCompat module) throws ReflectiveOperationException {
        Method call = ContentResolver.class.getMethod("call", Uri.class, String.class, String.class, Bundle.class);
        module.hook(call).intercept(chain -> {
            Uri uri = (Uri) chain.getArg(0);
            String method = (String) chain.getArg(1);
            if (uri == null || !LAUNCHER_AUTHORITY.equals(uri.getAuthority())
                    || !UPDATE_DOCK_METHOD.equals(method)) {
                return chain.proceed();
            }
            String argJson = (String) chain.getArg(2);
            Bundle extras = (Bundle) chain.getArg(3);
            handleDockUpdate(argJson, extras);
            return new Bundle();
        });
    }

    private void adaptLinkerWhiteList(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> wl = Class.forName("android.app.OplusWhiteListManager", false, loader);
            module.hook(wl.getDeclaredConstructor(Context.class)).intercept(chain -> null);
            module.hook(wl.getDeclaredMethod("addStageProtectInfo", String.class, long.class))
                    .intercept(chain -> null);
            module.hook(wl.getDeclaredMethod("removeStageProtectInfo", String.class))
                    .intercept(chain -> null);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook OplusWhiteListManager in com.oplus.linker", error);
        }

        try {
            Class<?> selfProtect = Class.forName("com.oplus.synergy.utils.SelfProtectUtils", false, loader);
            for (Method m : selfProtect.getDeclaredMethods()) {
                String name = m.getName();
                if ("startProtect".equals(name) || "removeProtect".equals(name)) {
                    module.hook(m).intercept(chain -> null);
                }
            }
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook SelfProtectUtils in com.oplus.linker", error);
        }
    }

    private void handleDockUpdate(String argJson, Bundle extras) {
        Context context = CompatSupport.currentApplication();
        if (context == null) return;
        ensurePrefObserver(context);
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            if (!CompatPrefs.isAppRelayNotificationEnabled(context)) {
                nm.cancel(NOTIFY_ID);
                Log.d(TAG, "App Relay notification disabled by compat setting");
                return;
            }
            if (!CompatPrefs.isPeerAppRelayEnabled(context)) {
                nm.cancel(NOTIFY_ID);
                Log.i(TAG, "Suppressed App Relay notification: phone App Relay switch is OFF");
                return;
            }
            if (TextUtils.isEmpty(argJson)) {
                nm.cancel(NOTIFY_ID);
                return;
            }
            JSONObject root = new JSONObject(argJson);
            JSONArray data = root.optJSONArray("data");
            if (data == null || data.length() == 0) {
                nm.cancel(NOTIFY_ID);
                Log.i(TAG, "App Relay cue cleared");
                return;
            }
            Intent clickIntent = extras != null ? extras.getParcelable("intent_key") : null;
            if (clickIntent == null) {
                Log.w(TAG, "App Relay dock update missing intent_key");
                return;
            }
            JSONObject item = data.optJSONObject(0);
            JSONObject extra = item != null ? item.optJSONObject("extra_data") : null;
            String pkgName = extra != null ? extra.optString("key_package_name", "") : "";
            String deviceName = extra != null ? extra.optString("key_device_name", "") : "";
            String iconUrl = extra != null ? extra.optString("icon_url", "") : "";

            String appName = resolveAppName(context, pkgName);
            Bitmap largeIcon = loadIconBitmap(context, iconUrl);

            if (channelCreated.compareAndSet(false, true)) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, LABEL_APP_RELAY, NotificationManager.IMPORTANCE_HIGH);
                channel.setSound(null, null);
                channel.enableVibration(false);
                nm.createNotificationChannel(channel);
            }

            PendingIntent pending = PendingIntent.getService(
                    context, NOTIFY_ID, clickIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            String title = TextUtils.isEmpty(deviceName)
                    ? LABEL_APP_RELAY + " \u00b7 " + appName
                    : LABEL_FROM_PREFIX + deviceName + " \u00b7 " + appName;
            String text = LABEL_TAP_CONTINUE + appName;

            Notification.Builder builder = new Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(resolveSmallIcon(context))
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true);
            if (largeIcon != null) {
                builder.setLargeIcon(largeIcon);
            }
            nm.notify(NOTIFY_ID, builder.build());
            Log.i(TAG, "Displayed App Relay notification for " + pkgName + " (" + appName + ")");
        } catch (Throwable error) {
            Log.w(TAG, "Failed to bridge App Relay dock update", error);
        }
    }

    private void ensurePrefObserver(Context context) {
        if (!prefObserverRegistered.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        try {
            ContentObserver observer = new ContentObserver(mainHandler) {
                @Override
                public void onChange(boolean selfChange) {
                    if (!CompatPrefs.isAppRelayNotificationEnabled(app)
                            || !CompatPrefs.isPeerAppRelayEnabled(app)) {
                        NotificationManager nm = (NotificationManager) app
                                .getSystemService(Context.NOTIFICATION_SERVICE);
                        if (nm != null) nm.cancel(NOTIFY_ID);
                        Log.i(TAG, "Cancelled active App Relay notification after local or phone toggle OFF");
                    }
                }
            };
            Uri localUri = Uri.parse("content://com.oplus.appplatform.settings/global/"
                    + CompatPrefs.KEY_NOTIFY_APP_RELAY);
            Uri peerUri = Uri.parse("content://com.oplus.appplatform.settings/global/"
                    + CompatPrefs.KEY_PEER_APP_RELAY);
            app.getContentResolver().registerContentObserver(localUri, false, observer);
            app.getContentResolver().registerContentObserver(peerUri, false, observer);
        } catch (Throwable error) {
            Log.w(TAG, "Could not register App Relay notification observer", error);
        }
    }

    private static String resolveAppName(Context context, String pkgName) {
        try {
            SharedPreferences sp = context.getSharedPreferences("sp_icon", Context.MODE_PRIVATE);
            String saved = sp.getString("key_appName", "");
            if (!TextUtils.isEmpty(saved)) return saved;
        } catch (Throwable ignored) {}
        if (!TextUtils.isEmpty(pkgName)) {
            try {
                PackageManager pm = context.getPackageManager();
                ApplicationInfo info = pm.getApplicationInfo(pkgName, 0);
                CharSequence label = info.loadLabel(pm);
                if (!TextUtils.isEmpty(label)) return label.toString();
            } catch (Throwable ignored) {}
            return pkgName;
        }
        return LABEL_APP_RELAY;
    }

    private static Bitmap loadIconBitmap(Context context, String iconUrl) {
        if (TextUtils.isEmpty(iconUrl)) return null;
        try (InputStream stream = context.getContentResolver().openInputStream(Uri.parse(iconUrl))) {
            return stream != null ? BitmapFactory.decodeStream(stream) : null;
        } catch (Throwable error) {
            Log.w(TAG, "Could not load App Relay icon bitmap from " + iconUrl, error);
            return null;
        }
    }

    private static int resolveSmallIcon(Context context) {
        int id = context.getApplicationInfo().icon;
        return id != 0 ? id : android.R.drawable.stat_sys_data_bluetooth;
    }
}

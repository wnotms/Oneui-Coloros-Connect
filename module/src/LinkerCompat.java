package local.tabs9.opluscompat;

import android.app.BackgroundServiceStartNotAllowedException;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.database.ContentObserver;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.Settings;
import android.util.Log;
import dalvik.system.BaseDexClassLoader;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LinkerCompat extends XposedModule {
    private static final String TAG = "TabS9Oplus";
    private static final ComponentName FRAMEWORK = new ComponentName(
            "com.heytap.accessory", "com.oplus.pantaconnect.datatrans.platform.services.FrameworkService");
    private static final Set<String> CLIENTS = new HashSet<>(Arrays.asList(
            "com.oplus.linker", "com.heytap.accessory", "com.oplus.padconnect", "com.oplus.ndsf",
            "com.oplus.account", "com.oplus.dfs"));
    private final ServiceConnection frameworkConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {}
        @Override public void onServiceDisconnected(ComponentName name) {}
    };
    private boolean frameworkBound;

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        if (!CLIENTS.contains(param.getPackageName())) return;
        if (Build.VERSION.SDK_INT < 35 || !"samsung".equalsIgnoreCase(Build.MANUFACTURER)) return;
        if (!"SM-X710".equals(Build.MODEL) || Build.VERSION.SDK_INT != 35) {
            log(Log.WARN, TAG, "Running on untested Samsung device/SDK: "
                    + Build.MODEL + " (SDK " + Build.VERSION.SDK_INT + ")");
        }
        ClassLoader loader = param.getDefaultClassLoader();
        if ("com.oplus.account".equals(param.getPackageName())) {
            try {
                new AccountStabilityCompat().installInAccount(this, loader);
            } catch (ReflectiveOperationException | LinkageError e) {
                log(Log.ERROR, TAG, "Adapting com.oplus.account failed", e);
            }
            return;
        }
        try {
            Method append = BaseDexClassLoader.class.getDeclaredMethod("addDexPath", String.class);
            append.invoke(loader, getModuleApplicationInfo().sourceDir);
            Class.forName("com.oplus.wrapper.os.SystemProperties", false, loader);
            log(Log.INFO, TAG, "ColorOS classes available in " + param.getPackageName());
            if ("com.oplus.linker".equals(param.getPackageName())) {
                adaptSettingsObservers(false);
                adaptOplusSplitScreen(loader);
                adaptAppSwitchObserver(loader);
                openAndroidLocationSettings(loader);
                adaptDiscoverySettings(loader);
                adaptTopActivityLookup(loader);
                new AppRelayBridge().install(this, loader);
            }
            if ("com.oplus.padconnect".equals(param.getPackageName())) {
                adaptOplusSplitScreen(loader);
                adaptAppSwitchObserver(loader);
                adaptMultiSystemLookup(loader);
                VirtualCommBridge.getInstance().installInPadConnect(this, loader);
                ScreenMirrorBridge.getInstance().installInPadConnect(this, loader);
                adaptMirrorHints(loader);
                adaptPadQrEndpoint(loader);
                initializePairingDataBus(loader);
                tracePadDiscovery(loader);
                new OdmfCompat().install(this, loader, getModuleApplicationInfo().nativeLibraryDir);
                new PadP2pRetry().install(this, loader);
                new PadFeatureCompat().install(this, loader);
            }
            if ("com.heytap.accessory".equals(param.getPackageName())) {
                adaptSettingsObservers(false);
                adaptAccessorySettings();
                adaptAppSwitchObserver(loader);
                adaptTransportStart();
                SecurePairLink securePairLink = new SecurePairLink();
                new BluetoothCompat().install(this, loader, securePairLink);
                new BleScanThrottleGuard().install(this, loader);
                securePairLink.install(this, loader);
                new PairingAgentStartup().install(this, loader);
                new SenselessReconnect().install(this, loader);
                adaptAccessoryProcessProtection(loader);
                new PadConnectCertificate().install(this, loader);
                VirtualCommOafXml.installInAccessory(this, loader);
                traceAccessoryModelLookup(loader);
                adaptWifiCastHint(loader, "setCastStatus");
                new P2pGroupSetup().install(this, loader);
                adaptPadQrModel(loader);
                new P2pMirrorCompletion().install(this, loader);
                DfsCompat.installInAccessory(this, loader);
                new AccountStabilityCompat().installInAccessory(this, loader);
            }
            if ("com.oplus.ndsf".equals(param.getPackageName())) {
                adaptSettingsObservers(true);
                new AccountStabilityCompat().installInNdsf(this, loader);
            }
            if ("com.oplus.dfs".equals(param.getPackageName())) {
                new DfsCompat().install(this, loader);
            }
        } catch (ReflectiveOperationException | LinkageError e) {
            log(Log.ERROR, TAG, "Loading ColorOS classes in " + param.getPackageName(), e);
        }
    }

    private void adaptAccessoryProcessProtection(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> manager = Class.forName("pg.c", false, loader);
        Class<?> accessory = Class.forName("ke.a", false, loader);
        Class<?> whitelist = Class.forName("android.app.OplusWhiteListManager", false, loader);
        Class<?> callback = Class.forName("com.oplus.app.IOplusProtectConnection", false, loader);
        Method event = HookLookup.findDeclaredMethod(manager, "x", null, accessory, String.class, int.class);
        Method add = whitelist.getDeclaredMethod(
                "addStageProtectInfo", String.class, List.class, String.class, long.class, callback);
        Method remove = whitelist.getDeclaredMethod("removeStageProtectInfo", String.class);
        ThreadLocal<Boolean> dispatching = new ThreadLocal<>();

        // These vendor-specific calls change process retention. Keep the event dispatcher running
        // with One UI's normal process policy so connected apps can receive their capability events.
        hook(whitelist.getDeclaredConstructor(Context.class)).intercept(chain ->
                Boolean.TRUE.equals(dispatching.get()) ? null : chain.proceed());
        hook(add).intercept(chain -> Boolean.TRUE.equals(dispatching.get()) ? null : chain.proceed());
        hook(remove).intercept(chain -> Boolean.TRUE.equals(dispatching.get()) ? null : chain.proceed());
        hook(event).intercept(chain -> {
            Boolean previous = dispatching.get();
            dispatching.set(true);
            try {
                return chain.proceed();
            } finally {
                if (previous == null) dispatching.remove();
                else dispatching.set(previous);
            }
        });
        log(Log.INFO, TAG, "Installed the accessory event process-policy adapter");
    }

    private void adaptTransportStart() throws ReflectiveOperationException {
        hook(ContextWrapper.class.getMethod("startService", Intent.class)).intercept(chain -> {
            Intent intent = (Intent) chain.getArg(0);
            if (intent == null || !FRAMEWORK.equals(intent.getComponent())
                    || intent.getAction() != null || intent.getExtras() != null) return chain.proceed();
            try {
                return chain.proceed();
            } catch (BackgroundServiceStartNotAllowedException error) {
                Context context = ((Context) chain.getThisObject()).getApplicationContext();
                synchronized (frameworkConnection) {
                    if (!frameworkBound) {
                        frameworkBound = context.bindService(intent, frameworkConnection, Context.BIND_AUTO_CREATE);
                    }
                    if (!frameworkBound) throw error;
                }
                log(Log.INFO, TAG, "Bound AccessoryFramework transport");
                return FRAMEWORK;
            }
        });
    }

    private void traceAccessoryModelLookup(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> assets = Class.forName("q9.a", false, loader);
        hook(assets.getDeclaredMethod("d")).intercept(chain -> {
            try {
                Object result = chain.proceed();
                log(Log.INFO, TAG, "ColorOS model lookup returned " + (result instanceof String ? "a model" : "no model"));
                return result;
            } catch (Exception | LinkageError error) {
                log(Log.WARN, TAG, "ColorOS model lookup failed", error);
                throw error;
            }
        });
    }

    private void tracePadDiscovery(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> sdk = Class.forName(
                "com.oplus.pantaconnect.sdk.connectionservice.connection.ConnectionServiceImpl", false, loader);
        for (Method method : sdk.getDeclaredMethods()) {
            String name = method.getName();
            if (name.equals("getModelId") || name.equals("startGlobalDeviceAdvertising")) {
                hook(method).intercept(chain -> {
                    CompletableFuture<?> result = (CompletableFuture<?>) chain.proceed();
                    result.whenComplete((value, failure) -> {
                        Throwable cause = failure == null ? null
                                : failure.getCause() == null ? failure : failure.getCause();
                        String status = cause == null ? "result present=" + (value != null && value != Boolean.FALSE)
                                : cause.getClass().getSimpleName() + ": " + cause.getMessage();
                        log(Log.INFO, TAG, name + " " + status);
                    });
                    return result;
                });
            }
        }
    }

    private void adaptAccessorySettings() throws ReflectiveOperationException {
        traceAccessorySetting(Settings.Secure.class.getMethod(
                "putString", ContentResolver.class, String.class, String.class));
        traceAccessorySetting(Settings.Secure.class.getMethod(
                "putInt", ContentResolver.class, String.class, int.class));
        traceAccessorySetting(Settings.Global.class.getMethod(
                "putInt", ContentResolver.class, String.class, int.class));
    }

    private void traceAccessorySetting(Method write) {
        hook(write).intercept(chain -> {
            try {
                return chain.proceed();
            } catch (SecurityException error) {
                if (error.getMessage() == null
                        || !error.getMessage().contains("android.permission.WRITE_SECURE_SETTINGS")) throw error;
                String key = (String) chain.getArg(1);
                if ("ptc_connect_caller".equals(key) || "oaf_scan_disabled".equals(key)
                        || "touch_interactions_support".equals(key)
                        || "oaf_device_screen_state".equals(key)) return false;
                log(Log.INFO, TAG, "One UI denied AccessoryFramework setting " + key);
                throw error;
            }
        });
    }

    private void adaptTopActivityLookup(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> utils = Class.forName("com.oplus.linker.synergy.util.Util", false, loader);
        hook(utils.getDeclaredMethod("getTopActivity", Context.class)).intercept(chain -> {
            try {
                return chain.proceed();
            } catch (NoClassDefFoundError error) {
                if (error.getMessage() == null || !error.getMessage().contains("android/common/OplusFrameworkFactory")) {
                    throw error;
                }
                return null;
            }
        });
    }

    private void adaptDiscoverySettings(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> utils = Class.forName(
                "com.oplus.linker.plugin.devicediscovery.util.DeviceUtil", false, loader);
        keepSystemSettings(utils.getDeclaredMethod("checkAndStartOrStopWfd", Context.class, boolean.class));
        Class<?> pcSettings = Class.forName(
                "com.oplus.linker.synergy.common.settings.ConnectPCSettingsValueProxy", false, loader);
        keepSystemSettings(pcSettings.getDeclaredMethod("setPCSwitchPanelState", Context.class, int.class));
    }

    private void keepSystemSettings(Method method) {
        hook(method).intercept(chain -> {
            try {
                return chain.proceed();
            } catch (SecurityException error) {
                if (error.getMessage() == null
                        || !error.getMessage().contains("android.permission.WRITE_SECURE_SETTINGS")) {
                    throw error;
                }
                log(Log.INFO, TAG, "Keeping One UI setting for " + method.getName());
                return null;
            }
        });
    }

    private void openAndroidLocationSettings(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> utils = Class.forName("com.oplus.linker.synergy.ActivityUtils", false, loader);
        hook(utils.getDeclaredMethod("openLocationSensor", Context.class)).intercept(chain -> {
            Context context = (Context) chain.getArg(0);
            LocationManager location = context.getSystemService(LocationManager.class);
            if (!location.isLocationEnabled()) {
                Intent settings = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(settings);
            }
            return null;
        });
    }

    private void adaptOplusSplitScreen(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> manager = Class.forName("com.oplus.splitscreen.OplusSplitScreenManager", false, loader);
        // One UI does not provide ColorOS split-screen state through its binder.
        hook(manager.getDeclaredMethod("isInSplitScreenMode")).intercept(chain -> false);
    }

    private void adaptAppSwitchObserver(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> manager = Class.forName("com.oplus.app.OplusAppSwitchManager", false, loader);
        Class<?> observer = Class.forName("com.oplus.app.OplusAppSwitchManager$OnAppSwitchObserver", false, loader);
        Class<?> config = Class.forName("com.oplus.app.OplusAppSwitchConfig", false, loader);
        hook(manager.getDeclaredMethod("registerAppSwitchObserver", Context.class, observer, config))
                .intercept(chain -> false);
        hook(manager.getDeclaredMethod("unregisterAppSwitchObserver", Context.class, observer))
                .intercept(chain -> false);
    }

    private void adaptMultiSystemLookup(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> multiUser = Class.forName("com.oplus.multiuser.OplusMultiUserManager", false, loader);
        // The OEM API uses USER_NULL when there is no ColorOS Multi-System user.
        hook(multiUser.getDeclaredMethod("getMultiSystemUserIdNoCheck")).intercept(chain -> -10000);
    }

    private void adaptMirrorHints(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> cast = Class.forName("com.oplus.sdp.ub.b", false, loader);
        // Allow the first-frame and teardown callbacks to finish if One UI denies the display hints.
        keepSystemSettings(HookLookup.findDeclaredMethod(cast, "h", void.class, int.class));
        ThreadLocal<Boolean> updatingWifiDisplay = new ThreadLocal<>();
        Method write = Settings.Global.class.getMethod("putInt", ContentResolver.class, String.class, int.class);
        hook(write).intercept(chain -> {
            if (!Boolean.TRUE.equals(updatingWifiDisplay.get()) || !"wifi_display_on".equals(chain.getArg(1))) {
                return chain.proceed();
            }
            try {
                return chain.proceed();
            } catch (SecurityException error) {
                if (error.getMessage() == null
                        || !error.getMessage().contains("android.permission.WRITE_SECURE_SETTINGS")) throw error;
                log(Log.INFO, TAG, "Keeping One UI Wi-Fi display setting during PadConnect mirroring");
                return false;
            }
        });
        hook(HookLookup.findDeclaredMethod(cast, "i", void.class, boolean.class)).intercept(chain -> {
            if (Boolean.TRUE.equals(updatingWifiDisplay.get())) return chain.proceed();
            updatingWifiDisplay.set(true);
            try {
                return chain.proceed();
            } finally {
                updatingWifiDisplay.remove();
            }
        });
        Class<?> consistency = Class.forName("com.oplus.sdp.fb.a", false, loader);
        keepSystemSettings(HookLookup.findDeclaredMethod(consistency, "b", void.class, Context.class, int.class));
        adaptWifiCastHint(loader, "setCastContent");
    }

    private void adaptWifiCastHint(ClassLoader loader, String name) throws ReflectiveOperationException {
        Class<?> wifi = Class.forName("android.net.wifi.oplus.p2p.OplusWifiP2pManager", false, loader);
        Field service = wifi.getDeclaredField("mService");
        service.setAccessible(true);
        hook(wifi.getDeclaredMethod(name, int.class, int.class, int.class, String.class)).intercept(chain -> {
            if (service.get(chain.getThisObject()) != null) return chain.proceed();
            log(Log.INFO, TAG, "ColorOS Wi-Fi cast hint unavailable on One UI: " + name);
            return null;
        });
    }

    private void adaptPadQrEndpoint(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> connect = Class.forName("com.oplus.padconnect.linkmanager.ConnectUtil", false, loader);
        hook(connect.getDeclaredMethod("h")).intercept(chain -> {
            String endpoint = (String) chain.proceed();
            if (endpoint != null && !endpoint.isEmpty()) return endpoint;
            // ColorOS AppFeatureProvider stores this prefix as com.oplus.padconnect.QR_url.
            // PadConnect appends its live pairing payload and renders the image locally.
            return "https://pc-assistant-cn.allawnfs.com/h5/index.html?param=";
        });
        Class<?> scan = Class.forName("com.oplus.padconnect.cast.ui.ScanConnectView", false, loader);
        hook(scan.getDeclaredMethod("setQRImage", android.graphics.Bitmap.class)).intercept(chain -> {
            Object result = chain.proceed();
            if (chain.getArg(0) != null) log(Log.INFO, TAG, "PadConnect displayed its generated pairing QR image");
            return result;
        });
    }

    private void initializePairingDataBus(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> pairing = Class.forName("com.oplus.padconnect.cast.ui.DeviceConnectActivity", false, loader);
        Class<?> linkManager = Class.forName("com.oplus.padconnect.linkmanager.LinkManager", false, loader);
        Method getManager = HookLookup.findSingletonGetter(linkManager, "q");
        Method initialize = linkManager.getDeclaredMethod("t");
        Field publishers = linkManager.getField("e");
        Field subscriber = linkManager.getField("f");
        hook(pairing.getDeclaredMethod("onCreate", Bundle.class)).intercept(chain -> {
            Object result = chain.proceed();
            try {
                Object manager = getManager.invoke(null);
                if (!((AtomicBoolean) publishers.get(manager)).get()
                        || !((AtomicBoolean) subscriber.get(manager)).get()) {
                    // A direct launch of the original pairing dialog skips the settings page's
                    // initialization. The phone waits for the resulting version/status messages.
                    initialize.invoke(manager);
                    log(Log.INFO, TAG, "Initialized PadConnect DataBus from the original pairing entry");
                }
            } catch (ReflectiveOperationException error) {
                log(Log.WARN, TAG, "PadConnect could not initialize DataBus from pairing", error);
            }
            return result;
        });
    }

    private void adaptPadQrModel(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> qr = Class.forName("fr.b", false, loader);
        Field server = Class.forName("zc.d0", false, loader).getField("b");
        Field assetProvider = Class.forName("zc.i0", false, loader).getField("e");
        Method providerValue = Class.forName("hy.l", false, loader).getMethod("getValue");
        Method readModel = Class.forName("ba.b", false, loader).getDeclaredMethod("b");
        hook(qr.getDeclaredMethod("b", Bundle.class)).intercept(chain -> {
            Bundle parameters = (Bundle) chain.getArg(0);
            // DeviceType.PAD in AccessoryFramework 15.6.45. The PadConnect page can
            // start the QR request before LinkManager has received the model it uses for ads.
            if (parameters.getInt("qr_deviceType", -1) != 10
                    || !parameters.getString("qr_model_id", "").isEmpty()) return chain.proceed();
            Object provider = providerValue.invoke(assetProvider.get(server.get(null)));
            Object model = readModel.invoke(provider);
            if (!(model instanceof String) || !((String) model).matches("[0-9A-Fa-f]{6}")) {
                return chain.proceed();
            }
            Bundle completed = new Bundle(parameters);
            completed.putString("qr_model_id", (String) model);
            log(Log.INFO, TAG, "Filled the missing QR model using the original AccessoryFramework provider");
            return chain.proceed(new Object[] { completed });
        });
    }

    private void adaptSettingsObservers(boolean distributedService) throws ReflectiveOperationException {
        Method register = ContentResolver.class.getMethod(
                "registerContentObserver", Uri.class, boolean.class, ContentObserver.class);
        hook(register).intercept(chain -> {
            Uri uri = (Uri) chain.getArg(0);
            if (uri == null) return chain.proceed();
            String authority = uri.getAuthority();
            boolean missingDsfSettings = distributedService && authority == null
                    && "ndsf_strengthen_service_dsf".equals(uri.getLastPathSegment());
            if (!missingDsfSettings && !"com.oplus.appplatform.settings".equals(authority)) {
                return chain.proceed();
            }
            try {
                return chain.proceed();
            } catch (SecurityException error) {
                String message = error.getMessage();
                if (message == null || !message.startsWith(
                        "Failed to find provider " + authority + " for user ")) throw error;
                log(Log.INFO, TAG, "ColorOS settings notifications unavailable");
                return null;
            }
        });
    }
}

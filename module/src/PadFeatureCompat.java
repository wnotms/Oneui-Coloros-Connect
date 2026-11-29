package local.tabs9.opluscompat;

import android.app.DownloadManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.TileService;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;

/**
 * Adapts PadConnect's file receive/drag completion, received-file viewer intent,
 * and Quick Settings Tile lifecycle on Samsung One UI 7.
 */
final class PadFeatureCompat {
    private static final String TAG = "TabS9Oplus";
    private static final String ACTION_OPLUS_BROWSER_FILE = "oplus.intent.action.filemanager.BROWSER_FILE";
    private static final String PKG_COLOROS_FILEMANAGER = "com.coloros.filemanager";
    private static final String PKG_SAMSUNG_MYFILES = "com.sec.android.app.myfiles";
    private static final String FEATURE_HIGH_RESOLUTION = "oplus.software.padconnect.high_resolution";

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        adaptDragFileReceiveFallback(module, loader);
        adaptFileManagerRedirectAndTileLaunch(module);
        adaptQuickSettingsTile(module, loader);
        adaptAppRelayP2pStart(module, loader);
        adaptCastHighResolution(module, loader);
        Log.i(TAG, "Installed PadConnect file-receive, My Files, Quick Settings Tile, App Relay P2P, and 1080p cast adapters");
    }

    /**
     * Unlocks stock PadConnect 1080p short-edge screen mirroring (ColorOS high_resolution
     * feature flag) on Tab S9's 2560x1600 display, and resets FloatingWindowHelper.i0 /
     * Global.V before each c.c() check so toggling back to 720p in WebUI takes effect
     * immediately on the next cast session without restarting PadConnect.
     */
    private void adaptCastHighResolution(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> appFeatureUtils = Class.forName("com.oplus.sdp.m8.b", false, loader);
            Method getBoolean = appFeatureUtils.getDeclaredMethod(
                    "b", ContentResolver.class, String.class, boolean.class);
            module.hook(getBoolean).intercept(chain -> {
                String featureName = (String) chain.getArg(1);
                if (!FEATURE_HIGH_RESOLUTION.equals(featureName)) {
                    return chain.proceed();
                }
                ContentResolver resolver = (ContentResolver) chain.getArg(0);
                if (resolver == null) {
                    Context ctx = CompatSupport.currentApplication();
                    resolver = ctx != null ? ctx.getContentResolver() : null;
                }
                boolean enabled = CompatPrefs.isCastHighResEnabled(resolver);
                Log.i(TAG, "Cast resolution feature " + FEATURE_HIGH_RESOLUTION
                        + "=" + enabled + " (target=" + (enabled ? 1080 : 720) + "p)");
                return enabled;
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook AppFeatureProviderUtils.b for 1080p cast", error);
        }

        try {
            Class<?> floatHelper = Class.forName("com.oplus.padconnect.core.c", false, loader);
            Class<?> globalState = Class.forName("com.oplus.sdp.ub.u", false, loader);
            Field targetResField = floatHelper.getDeclaredField("i0");
            targetResField.setAccessible(true);
            Field globalHighResField = globalState.getDeclaredField("V");
            globalHighResField.setAccessible(true);
            module.hook(floatHelper.getDeclaredMethod("c")).intercept(chain -> {
                try {
                    targetResField.setInt(chain.getThisObject(), 720);
                    globalHighResField.setBoolean(null, false);
                } catch (Throwable error) {
                    Log.w(TAG, "Could not reset cast resolution state before c.c()", error);
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook FloatingWindowHelper.c for cast resolution reset", error);
        }
    }

    /**
     * When launching Cast Relay (P2P_CONNECT_BY_RELAY), SynergyService.c() clears
     * LinkManager.p (mPhoneSupportP2pConnect) before QueryP2POccupyStatus, and the peer
     * conflict callback does not set it back to true for relay (unlike start_mirror).
     * ConnectPadUtil.j() then silently returns without calling LinkManager.k(false),
     * leaving the notification stuck on cast-relaying. Once peer P2P non-occupied is
     * confirmed (Global.E == true), restore LinkManager.H(true) so P2P cast starts.
     */
    private void adaptAppRelayP2pStart(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> connectPadUtil = Class.forName("com.oplus.sdp.sb.b", false, loader);
            Class<?> linkMgrCls = Class.forName("com.oplus.padconnect.linkmanager.LinkManager", false, loader);
            Class<?> holderCls = Class.forName("com.oplus.padconnect.linkmanager.LinkManager$f", false, loader);
            Class<?> globalState = Class.forName("com.oplus.sdp.ub.u", false, loader);
            Field instanceField = holderCls.getDeclaredField("a");
            instanceField.setAccessible(true);
            Field supportP2pField = linkMgrCls.getDeclaredField("p");
            supportP2pField.setAccessible(true);
            Method setSupportP2p = linkMgrCls.getDeclaredMethod("H", boolean.class);
            Field peerNoOccupyField = globalState.getDeclaredField("E");
            peerNoOccupyField.setAccessible(true);

            module.hook(connectPadUtil.getDeclaredMethod("j", Context.class, String.class)).intercept(chain -> {
                String actionType = (String) chain.getArg(1);
                if ("P2P_CONNECT_BY_RELAY".equals(actionType)) {
                    try {
                        Object linkMgr = instanceField.get(null);
                        boolean peerNoOccupy = peerNoOccupyField.getBoolean(null);
                        boolean phoneSupport = linkMgr != null && supportP2pField.getBoolean(linkMgr);
                        if (linkMgr != null && peerNoOccupy && !phoneSupport) {
                            setSupportP2p.invoke(linkMgr, true);
                            Log.i(TAG, "Enabled mPhoneSupportP2pConnect for P2P_CONNECT_BY_RELAY");
                        }
                    } catch (Throwable error) {
                        Log.w(TAG, "Could not update mPhoneSupportP2pConnect for relay", error);
                    }
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook ConnectPadUtil.j for App Relay P2P", error);
        }

        // Delay CmdManagerUtils.relayWindowCmd(Context) by 350ms so SinkManager's background
        // thread finishes loading ODMF and opening OdmfSignalingServer (:7236) before the phone
        // launches background cast and attempts to connect to :7236.
        try {
            Class<?> cmdUtils = Class.forName("com.oplus.padconnect.core.CmdManagerUtils", false, loader);
            Method relayCmd = cmdUtils.getDeclaredMethod("relayWindowCmd", Context.class);
            ThreadLocal<Boolean> replaying = new ThreadLocal<>();
            Handler mainHandler = new Handler(Looper.getMainLooper());
            module.hook(relayCmd).intercept(chain -> {
                if (Boolean.TRUE.equals(replaying.get())) {
                    return chain.proceed();
                }
                Context ctx = (Context) chain.getArg(0);
                Log.i(TAG, "Delaying relayWindowCmd by 350ms until ODMF signaling server is listening");
                mainHandler.postDelayed(() -> {
                    replaying.set(Boolean.TRUE);
                    try {
                        relayCmd.invoke(null, ctx);
                    } catch (Throwable error) {
                        Log.w(TAG, "Delayed relayWindowCmd failed", error);
                    } finally {
                        replaying.remove();
                    }
                }, 350L);
                return null;
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook CmdManagerUtils.relayWindowCmd", error);
        }
    }

    /**
     * Without ColorOS's signature INJECT_EVENTS permission, DragFileServiceConsumerImpl's
     * simulated drag-to-third-app overlay cannot inject touch events and leaks an invisible
     * window while skipping the "files saved" notification. Complete cleanly by posting
     * the stock receive-complete notification directly once files are saved to Download/.
     */
    private void adaptDragFileReceiveFallback(LinkerCompat module, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> dragConsumer = Class.forName(
                "com.oplus.padconnect.icdf.fileservice.consumer.DragFileServiceConsumerImpl", false, loader);
        Class<?> fileUtils = Class.forName(
                "com.oplus.padconnect.icdf.fileservice.FileServiceUtils", false, loader);
        Class<?> notifMgr = Class.forName("com.oplus.sdp.qb.a", false, loader);
        Method setNeedNotif = fileUtils.getDeclaredMethod("setNeedNotificationFlag", boolean.class);
        Method getNotifMgr = notifMgr.getDeclaredMethod("b");
        Method showComplete = notifMgr.getDeclaredMethod("j", int.class);
        Field contextField = dragConsumer.getSuperclass().getDeclaredField("mContext");
        contextField.setAccessible(true);

        module.hook(dragConsumer.getDeclaredMethod("startDragToThirdApp", ArrayList.class)).intercept(chain -> {
            Context context = (Context) contextField.get(chain.getThisObject());
            if (context != null && context.checkSelfPermission("android.permission.INJECT_EVENTS")
                    == PackageManager.PERMISSION_GRANTED) {
                return chain.proceed();
            }
            ArrayList<?> files = (ArrayList<?>) chain.getArg(0);
            int count = files != null ? files.size() : 0;
            setNeedNotif.invoke(null, true);
            if (count > 0) {
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        Object mgr = getNotifMgr.invoke(null);
                        showComplete.invoke(mgr, count);
                    } catch (Throwable error) {
                        Log.w(TAG, "Could not show received-file notification", error);
                    }
                });
                Log.i(TAG, "Saved " + count + " dragged file(s) and posted completion notification");
            }
            return null;
        });
    }

    /**
     * 1. Redirects PadConnect's com.coloros.filemanager BROWSER_FILE intent (fired when
     *    tapping a received-file notification) to Samsung My Files / Downloads.
     * 2. Converts TileService.startActivity(Intent) into Android 14/15
     *    TileService.startActivityAndCollapse(PendingIntent) so tapping the Quick Settings
     *    tile cleanly collapses the One UI shade.
     */
    private void adaptFileManagerRedirectAndTileLaunch(LinkerCompat module)
            throws ReflectiveOperationException {
        Method startActivity = ContextWrapper.class.getMethod("startActivity", Intent.class);
        module.hook(startActivity).intercept(chain -> {
            Object receiver = chain.getThisObject();
            Intent intent = (Intent) chain.getArg(0);
            if (intent == null) return chain.proceed();

            if (ACTION_OPLUS_BROWSER_FILE.equals(intent.getAction())
                    && PKG_COLOROS_FILEMANAGER.equals(intent.getPackage())) {
                Context context = (Context) receiver;
                Intent replacement = buildDownloadsIntent(context);
                Log.i(TAG, "Redirected ColorOS file manager intent to " + replacement.getPackage());
                return chain.proceed(new Object[] {replacement});
            }

            if (receiver instanceof TileService) {
                TileService tile = (TileService) receiver;
                Intent launch = new Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                PendingIntent pi = PendingIntent.getActivity(
                        tile, 0, launch,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                tile.startActivityAndCollapse(pi);
                Log.i(TAG, "Collapsed One UI Quick Settings shade via startActivityAndCollapse");
                return null;
            }
            return chain.proceed();
        });
    }

    private static Intent buildDownloadsIntent(Context context) {
        Intent samsung = new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                .setPackage(PKG_SAMSUNG_MYFILES)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (samsung.resolveActivity(context.getPackageManager()) != null) {
            return samsung;
        }
        return new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    /**
     * 1. Prevents StatusBarManager.collapsePanels() SecurityException from aborting
     *    u.p(true) inside PadTileService.onClick().
     * 2. Refreshes the standard Android QS Tile via TileService.requestListeningState()
     *    whenever Global.m(castState) changes, since OplusTileManager is absent on One UI.
     */
    private void adaptQuickSettingsTile(LinkerCompat module, ClassLoader loader) {
        try {
            Class<?> sbm = Class.forName("com.oplus.wrapper.app.StatusBarManager", false, loader);
            module.hook(sbm.getDeclaredMethod("collapsePanels")).intercept(chain -> {
                try {
                    return chain.proceed();
                } catch (SecurityException | LinkageError ignored) {
                    return null;
                }
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook StatusBarManager.collapsePanels", error);
        }

        try {
            Class<?> globalState = Class.forName("com.oplus.sdp.ub.u", false, loader);
            Class<?> appClass = Class.forName("com.oplus.padconnect.PadConnectApplication", false, loader);
            Class<?> tileClass = Class.forName("com.oplus.padconnect.service.PadTileService", false, loader);
            Field appCtxField = appClass.getField("f");
            module.hook(globalState.getDeclaredMethod("m", int.class)).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Context ctx = (Context) appCtxField.get(null);
                    if (ctx != null) {
                        TileService.requestListeningState(ctx, new ComponentName(ctx, tileClass));
                    }
                } catch (Throwable ignored) {}
                return result;
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook Global.m for QS tile refresh", error);
        }
    }
}

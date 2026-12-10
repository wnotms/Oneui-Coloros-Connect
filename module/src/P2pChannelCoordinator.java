package local.tabs9.opluscompat;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates the high-speed Wi-Fi P2P transport for Communication Sharing:
 * - Event-driven ConnectivityManager / WifiP2pManager / WifiManager callbacks (zero polling).
 * - Automatic P2P negotiation, IPv4 + IPv6 gateway dispatch, and SlaveMasterIpv6Sync (msgId=209).
 * - Power-saving screen-off downgrade: after 60 seconds of screen-off (when no Screen Mirroring
 *   or App Relay session is active), releases Wi-Fi Direct and smoothly downgrades to the
 *   low-power Bluetooth RFCOMM channel, then instantly restores Wi-Fi P2P on screen-on.
 */
final class P2pChannelCoordinator {
    private static final String TAG = "TabS9VComm";
    private static final long P2P_NEGOTIATING_CHECK_MS = 2500L;
    private static final int MAX_P2P_NEGOTIATION_CHECKS = 6;
    private static final long P2P_REQUEST_COOLDOWN_MS = 15000L;
    private static final long P2P_CHANNEL_RETRY_MS = 10000L;
    private static final long SCREEN_OFF_P2P_DOWNGRADE_MS = 60L * 1000L;
    private static final long[] P2P_REQUEST_RETRY_DELAYS_MS = { 6000L, 12000L, 25000L };

    interface Host {
        Context getAppContext();
        ClassLoader getAppClassLoader();
        String getPeerBtAddress();
        boolean isOafConnected();
        boolean isDataCtrlReady();
        boolean isShareNetEnabled();
        void sendDatashredPublish(short msgId, byte[] payload);
        void sendDataChannelControl(int channelType, boolean requireChl, boolean force);
        void sendShareConfirmAndRequestChannel(int channelType);
        void sendRemoteConfigStatusUpdate();
        void publishTileState();
    }

    private final Host host;
    private final Handler worker;
    private final AtomicBoolean networkListenersRegistered = new AtomicBoolean();
    private final AtomicBoolean bridgeReceiverRegistered = new AtomicBoolean();

    // Only the worker operates on the device that it actually requested.
    private Object ownedPhone;
    private long requestGeneration;
    private long screenOffSince;
    private volatile boolean p2pChannelRequested;
    private volatile String activeP2pIface;
    private volatile String activeLocalP2pMac;
    private volatile String activeP2pGw;
    private volatile String activeP2pGw6;
    private volatile long lastP2pRequestElapsed;
    private volatile long p2pChannelRequestedElapsed;
    private volatile boolean screenOff;
    private volatile boolean p2pPausedForScreenOff;
    private volatile boolean masterP2pAvailable = true;

    private String gatewayRequestId;
    private String requestedGateway;
    private String requestedGateway6;
    private String requestedInterface;
    private String requestedPeer;
    private String pendingMasterGw;
    private String pendingMasterGw6;
    private long bridgeRetryAfter;
    private int p2pNegotiationAttempts;
    private int p2pRequestRetries;

    private final Runnable p2pMonitorTask = this::evaluateP2pState;
    private static final String ACTION_DOWNGRADE = "local.tabs9.opluscompat.action.SCREEN_OFF_DEADLINE";
    private AlarmManager alarms;
    private PendingIntent downgradeIntent;

    P2pChannelCoordinator(Host host, Handler worker) {
        this.host = host;
        this.worker = worker;
    }

    void initContext(Context ctx) {
        if (ctx == null) return;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            screenOff = pm != null && !pm.isInteractive();
        } catch (Throwable ignored) {
            screenOff = false;
        }
        if (screenOff && screenOffSince == 0) screenOffSince = SystemClock.elapsedRealtime();
        ensureNetworkEventListeners(ctx);
        ensureBridgeFailedReceiver(ctx);
    }

    boolean isP2pActive() {
        String gw = activeP2pGw;
        return gw != null && !gw.isEmpty();
    }

    boolean isScreenOn() {
        return !screenOff;
    }

    String getPreferredLocalP2pMac() {
        String mac = activeLocalP2pMac;
        return mac != null ? mac : getLocalP2pMac();
    }

    void resetRetryBackoff() {
        bridgeRetryAfter = 0L;
    }

    void onSharingStarted() {
        requestGeneration++;
        bridgeRetryAfter = 0L;
        p2pRequestRetries = 0;
        p2pPausedForScreenOff = false;
        p2pChannelRequested = false;
        activeP2pGw = null;
        activeP2pGw6 = null;
        pendingMasterGw = null;
        pendingMasterGw6 = null;
        startHighSpeedP2pFlow();
        if (screenOff) scheduleScreenOffDowngrade();
    }

    void onMasterConfigStatus(boolean p2pAvailable) {
        updateScreenState(host.getAppContext());
        boolean prev = masterP2pAvailable;
        masterP2pAvailable = p2pAvailable;
        if (!p2pAvailable) {
            return;
        }
        if (!prev && isSharingActive() && !p2pPausedForScreenOff && !isP2pActive() && isWifiEnabled()) {
            Log.i(TAG, "Master P2P became available (hotspot off / Wi-Fi on); upgrading to Wi-Fi P2P");
            bridgeRetryAfter = 0L;
            p2pRequestRetries = 0;
            startHighSpeedP2pFlow();
        }
    }

    void refreshScreenState(Context ctx) {
        if (ctx == null) ctx = host.getAppContext();
        if (ctx != null) updateScreenState(ctx);
    }

    boolean stopAndReleaseForUserOff() {
        requestGeneration++;
        worker.removeCallbacks(p2pMonitorTask);
        cancelScreenOffDowngrade();
        boolean hadP2p = p2pChannelRequested || activeP2pGw != null;
        p2pPausedForScreenOff = false;
        p2pNegotiationAttempts = 0;
        p2pRequestRetries = 0;
        p2pChannelRequested = false;
        activeP2pGw = null;
        activeP2pGw6 = null;
        activeP2pIface = null;
        pendingMasterGw = null;
        pendingMasterGw6 = null;
        dispatchP2pGateway("", "", "");
        return hadP2p;
    }

    void resetOnDisconnect() {
        bridgeRetryAfter = 0L;
        p2pNegotiationAttempts = 0;
        p2pRequestRetries = 0;
        p2pPausedForScreenOff = false;
        masterP2pAvailable = true;
        requestGeneration++;
        ownedPhone = null;
        p2pChannelRequested = false;
        activeP2pGw = null;
        activeP2pGw6 = null;
        activeP2pIface = null;
        pendingMasterGw = null;
        pendingMasterGw6 = null;
        worker.removeCallbacks(p2pMonitorTask);
        cancelScreenOffDowngrade();
        dispatchP2pGateway("", "", "");
    }

    void redispatchActiveGatewayIfMatches(String peerBtAddress) {
        if (gatewayRequestId != null && peerBtAddress != null
                && peerBtAddress.equalsIgnoreCase(requestedPeer)
                && activeP2pGw != null && activeP2pIface != null) {
            dispatchP2pGateway(activeP2pGw, activeP2pIface, activeP2pGw6);
        }
    }

    void onPadConnectP2pStateChanged(boolean p2pUp) {
        worker.post(() -> {
            if (screenOff) updateScreenState(host.getAppContext());
            if (!isSharingActive() || p2pPausedForScreenOff) return;
            p2pNegotiationAttempts = 0;
            scheduleP2pEvaluation(p2pUp ? 300L : 0L);
        });
    }

    void onSecondaryP2pTransportConnected() {
        if (screenOff) updateScreenState(host.getAppContext());
        if (!isSharingActive() || p2pPausedForScreenOff) return;
        p2pNegotiationAttempts = 0;
        scheduleP2pEvaluation(300L);
    }

    void applyMasterP2pGateway(String chlAddr, String chlAddrV6) {
        if (!host.isShareNetEnabled()) return;
        if (CompatSupport.isValidP2pGateway(chlAddr)
                && !p2pPausedForScreenOff
                && SystemClock.elapsedRealtime() >= bridgeRetryAfter) {
            String gw6 = CompatSupport.isValidP2pGateway6(chlAddrV6)
                    ? CompatSupport.stripIpv6Zone(chlAddrV6) : "";
            String iface = activeP2pIface != null
                    ? activeP2pIface : CompatSupport.findActiveP2pIface(true);
            if (iface != null) {
                pendingMasterGw = null;
                pendingMasterGw6 = null;
                activeP2pGw = chlAddr;
                activeP2pGw6 = gw6;
                activeP2pIface = iface;
                p2pNegotiationAttempts = 0;
                p2pRequestRetries = 0;
                worker.removeCallbacks(p2pMonitorTask);
                syncSlaveIpv6IfPresent(iface, activeLocalP2pMac);
                Log.i(TAG, "Master switched to HIGH-SPEED Wi-Fi P2P channel! gw="
                        + chlAddr + (gw6.isEmpty() ? "" : (" gw6=" + gw6)) + " iface=" + iface);
                dispatchP2pGateway(chlAddr, iface, gw6);
            } else {
                pendingMasterGw = chlAddr;
                pendingMasterGw6 = gw6;
                Log.i(TAG, "Cached master P2P gw=" + chlAddr
                        + " until local P2P interface finishes IPv4 assignment");
                p2pNegotiationAttempts = 0;
                scheduleP2pEvaluation(400L);
            }
        } else if ("192.168.199.2".equals(chlAddr)) {
            pendingMasterGw = null;
            pendingMasterGw6 = null;
            if (activeP2pGw != null) {
                activeP2pGw = null;
                activeP2pGw6 = null;
                dispatchP2pGateway("", "", "");
            }
        }
    }

    private boolean isSharingActive() {
        return host.isShareNetEnabled() && host.isOafConnected() && host.isDataCtrlReady();
    }

    private void evaluateP2pState() {
        if (!isSharingActive() || p2pPausedForScreenOff) {
            p2pNegotiationAttempts = 0;
            return;
        }
        String iface = CompatSupport.findActiveP2pIface(true);
        long now = SystemClock.elapsedRealtime();
        if (iface != null) {
            activeP2pIface = iface;
            if (activeP2pGw == null && pendingMasterGw != null && now >= bridgeRetryAfter) {
                applyMasterP2pGateway(pendingMasterGw, pendingMasterGw6);
                if (activeP2pGw != null) {
                    return;
                }
            }
            if (p2pChannelRequested && activeP2pGw != null) {
                // Steady state: rely purely on P2P/Wi-Fi/network callbacks (zero periodic polling).
                p2pNegotiationAttempts = 0;
                p2pRequestRetries = 0;
                return;
            }
            if (now < bridgeRetryAfter) {
                long waitMs = Math.max(500L, bridgeRetryAfter - now);
                scheduleP2pEvaluation(waitMs);
                return;
            }
            queryP2pGoMacAndSwitch(iface);
            if (p2pNegotiationAttempts < MAX_P2P_NEGOTIATION_CHECKS) {
                p2pNegotiationAttempts++;
                scheduleP2pEvaluation(P2P_NEGOTIATING_CHECK_MS);
            }
            return;
        }

        handleP2pInterfaceLost();
        if (!isWifiEnabled() || !masterP2pAvailable) {
            // Wi-Fi off or peer hotspot active: wait passively for state-change events.
            p2pNegotiationAttempts = 0;
            return;
        }
        if (now - lastP2pRequestElapsed >= P2P_REQUEST_COOLDOWN_MS && p2pNegotiationAttempts == 0) {
            lastP2pRequestElapsed = now;
            requestHighSpeedP2p();
        }
        if (p2pNegotiationAttempts < MAX_P2P_NEGOTIATION_CHECKS) {
            p2pNegotiationAttempts++;
            scheduleP2pEvaluation(P2P_NEGOTIATING_CHECK_MS);
        } else if (p2pRequestRetries < P2P_REQUEST_RETRY_DELAYS_MS.length) {
            long retryDelay = P2P_REQUEST_RETRY_DELAYS_MS[p2pRequestRetries++];
            p2pNegotiationAttempts = 0;
            lastP2pRequestElapsed = 0L;
            Log.i(TAG, "Wi-Fi P2P not up yet; scheduling retry #" + p2pRequestRetries
                    + " in " + retryDelay + "ms");
            scheduleP2pEvaluation(retryDelay);
        }
    }

    private void scheduleP2pEvaluation(long delayMs) {
        worker.removeCallbacks(p2pMonitorTask);
        if (delayMs <= 0L) {
            worker.post(p2pMonitorTask);
        } else {
            worker.postDelayed(p2pMonitorTask, delayMs);
        }
    }

    private void handleP2pInterfaceLost() {
        if (!p2pChannelRequested && activeP2pGw == null) return;
        Log.i(TAG, "Wi-Fi P2P interface disappeared; falling back to BT channel");
        p2pChannelRequested = false;
        activeP2pIface = null;
        activeP2pGw = null;
        activeP2pGw6 = null;
        pendingMasterGw = null;
        pendingMasterGw6 = null;
        dispatchP2pGateway("", "", "");
        host.sendDataChannelControl(2, true, false);
    }

    private void scheduleScreenOffDowngrade() {
        long deadline = screenOffSince + SCREEN_OFF_P2P_DOWNGRADE_MS;
        if (SystemClock.elapsedRealtime() >= deadline) {
            downgradeP2pForScreenOff();
        } else {
            if (alarms.canScheduleExactAlarms()) {
                try {
                    alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, downgradeIntent);
                    return;
                } catch (SecurityException e) {
                    Log.w(TAG, "Exact alarm access changed while scheduling screen-off downgrade", e);
                }
            }
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, downgradeIntent);
        }
    }

    private void cancelScreenOffDowngrade() {
        if (alarms == null) return;
        if (downgradeIntent != null) alarms.cancel(downgradeIntent);
    }

    private void updateScreenState(Context ctx) {
        if (ctx == null) return;
        PowerManager pm = ctx.getSystemService(PowerManager.class);
        if (pm == null) return;
        boolean off = !pm.isInteractive();
        if (screenOff == off) return;
        screenOff = off;
        screenOffSince = off ? SystemClock.elapsedRealtime() : 0L;
        if (host.isOafConnected() && host.isDataCtrlReady()) host.sendRemoteConfigStatusUpdate();
        if (off) {
            if (isSharingActive()) scheduleScreenOffDowngrade();
        } else {
            cancelScreenOffDowngrade();
            boolean wasPaused = p2pPausedForScreenOff;
            p2pPausedForScreenOff = false;
            if (isSharingActive() && isWifiEnabled() && masterP2pAvailable
                    && (wasPaused || !isP2pActive())) {
                bridgeRetryAfter = 0L;
                p2pRequestRetries = 0;
                Log.i(TAG, wasPaused
                        ? "Screen on; restoring high-speed Wi-Fi P2P channel"
                        : "Screen on while in BT mode; retrying high-speed Wi-Fi P2P channel");
                startHighSpeedP2pFlow();
            }
        }
    }

    void onCastIdle() {
        worker.post(() -> {
            if (readCastState() != 0) return;
            if (!host.isShareNetEnabled()) releaseHighSpeedP2pIfOwned();
            else if (screenOff && isSharingActive() && !p2pPausedForScreenOff) scheduleScreenOffDowngrade();
        });
    }

    private void downgradeP2pForScreenOff() {
        Context ctx = host.getAppContext();
        if (ctx == null) return;
        updateScreenState(ctx);
        if (!screenOff || p2pPausedForScreenOff || !isSharingActive()
                || SystemClock.elapsedRealtime() - screenOffSince < SCREEN_OFF_P2P_DOWNGRADE_MS) return;
        int castState = readCastState();
        if (castState != 0) {
            Log.i(TAG, "Keeping P2P active during screen-off because cast/relay is active (state="
                    + castState + ")");
            return;
        }
        requestGeneration++;

        p2pPausedForScreenOff = true;
        worker.removeCallbacks(p2pMonitorTask);
        p2pNegotiationAttempts = 0;
        p2pRequestRetries = 0;
        p2pChannelRequested = false;
        activeP2pGw = null;
        activeP2pGw6 = null;
        activeP2pIface = null;
        pendingMasterGw = null;
        pendingMasterGw6 = null;
        dispatchP2pGateway("", "", "");
        host.sendDataChannelControl(1, false, false);
        host.sendDataChannelControl(2, true, false);
        releaseHighSpeedP2pIfOwned();
        host.publishTileState();
        Log.i(TAG, "Screen off >60s; downgraded Communication Sharing from Wi-Fi P2P to BT power-saving mode");
    }

    private void ensureBridgeFailedReceiver(Context ctx) {
        if (!bridgeReceiverRegistered.compareAndSet(false, true)) return;
        try {
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String id = intent.getStringExtra(VirtualDataEthService.EXTRA_REQUEST_ID);
                    worker.post(() -> {
                        if (id == null || !id.equals(gatewayRequestId)
                                || !host.isShareNetEnabled() || !host.isOafConnected()) return;
                        bridgeRetryAfter = SystemClock.elapsedRealtime() + 30000L;
                        p2pNegotiationAttempts = 0;
                        p2pChannelRequested = false;
                        activeP2pGw = null;
                        activeP2pGw6 = null;
                        dispatchP2pGateway("", "", "");
                        host.sendShareConfirmAndRequestChannel(2);
                        if (!p2pPausedForScreenOff) {
                            scheduleP2pEvaluation(30500L);
                        }
                    });
                }
            }, new IntentFilter(VirtualDataEthService.ACTION_BRIDGE_FAILED),
                    "local.tabs9.opluscompat.permission.BRIDGE_STATUS", null, Context.RECEIVER_EXPORTED);
        } catch (Throwable error) {
            bridgeReceiverRegistered.set(false);
            Log.w(TAG, "Could not register bridge failure receiver", error);
        }
    }

    private void ensureNetworkEventListeners(Context ctx) {
        if (!networkListenersRegistered.compareAndSet(false, true)) return;
        alarms = ctx.getSystemService(AlarmManager.class);
        Intent alarm = new Intent(ACTION_DOWNGRADE).setPackage(ctx.getPackageName())
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_RECEIVER_REGISTERED_ONLY);
        downgradeIntent = PendingIntent.getBroadcast(ctx, 0, alarm, PendingIntent.FLAG_IMMUTABLE);
        ctx.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                downgradeP2pForScreenOff();
            }
        }, new IntentFilter(ACTION_DOWNGRADE), null, worker, Context.RECEIVER_NOT_EXPORTED);
        // SCREEN_OFF can be deferred for a background process. Display changes
        // let the active session start the same elapsed-time deadline sooner.
        DisplayManager displays = ctx.getSystemService(DisplayManager.class);
        if (displays != null) displays.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) {}
            @Override public void onDisplayRemoved(int id) {}
            @Override public void onDisplayChanged(int id) {
                if (id == Display.DEFAULT_DISPLAY) updateScreenState(ctx);
            }
        }, worker);
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
            filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(action) || Intent.ACTION_SCREEN_ON.equals(action)) {
                        worker.post(() -> updateScreenState(c));
                    } else if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                        int state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN);
                        if (state == WifiManager.WIFI_STATE_ENABLED) {
                            worker.post(() -> {
                                if (host.isOafConnected() && host.isDataCtrlReady()) {
                                    host.sendRemoteConfigStatusUpdate();
                                    if (host.isShareNetEnabled() && !p2pPausedForScreenOff) {
                                        bridgeRetryAfter = 0L;
                                        Log.i(TAG, "Wi-Fi turned ON while sharing; resuming high-speed P2P flow");
                                        startHighSpeedP2pFlow();
                                    }
                                }
                            });
                        } else if (state == WifiManager.WIFI_STATE_DISABLED
                                || state == WifiManager.WIFI_STATE_DISABLING) {
                            worker.post(() -> {
                                worker.removeCallbacks(p2pMonitorTask);
                                p2pNegotiationAttempts = 0;
                                if (host.isOafConnected() && host.isDataCtrlReady()) {
                                    handleP2pInterfaceLost();
                                    host.sendRemoteConfigStatusUpdate();
                                }
                            });
                        }
                    } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)
                            || WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
                        worker.post(() -> {
                            if (!isSharingActive() || p2pPausedForScreenOff) return;
                            p2pNegotiationAttempts = 0;
                            scheduleP2pEvaluation(150L);
                        });
                    }
                }
            }, filter, Context.RECEIVER_EXPORTED);
        } catch (Throwable error) {
            networkListenersRegistered.set(false);
            Log.w(TAG, "Could not register Wi-Fi/P2P/Screen state receiver", error);
            return;
        }

        // Event-driven ConnectivityManager callbacks avoid background polling for network changes.
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                NetworkRequest netReq = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                        .build();
                cm.registerNetworkCallback(netReq, new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) {
                        onConnectivityNetworkEvent();
                    }

                    @Override public void onLost(Network network) {
                        onConnectivityNetworkEvent();
                    }
                }, worker);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not register ConnectivityManager network callback", error);
        }
    }

    private void onConnectivityNetworkEvent() {
        if (!isSharingActive() || p2pPausedForScreenOff) return;
        if (p2pChannelRequested && activeP2pGw != null) {
            if (CompatSupport.findActiveP2pIface(true) == null) {
                handleP2pInterfaceLost();
            }
            return;
        }
        p2pNegotiationAttempts = 0;
        scheduleP2pEvaluation(200L);
    }

    void dispatchP2pGateway(String gwIp, String iface, String gw6Ip) {
        Context ctx = host.getAppContext();
        if (ctx == null) return;
        String peer = host.getPeerBtAddress();
        String id = gatewayRequestId;
        String safeGw6 = gw6Ip != null ? gw6Ip : "";
        if (gwIp == null || gwIp.isEmpty()) {
            peer = requestedPeer;
            gatewayRequestId = null;
            safeGw6 = "";
        } else {
            if (id == null || !gwIp.equals(requestedGateway) || !iface.equals(requestedInterface)
                    || !safeGw6.equals(requestedGateway6)
                    || peer == null || !peer.equalsIgnoreCase(requestedPeer)) {
                id = UUID.randomUUID().toString();
            }
            gatewayRequestId = id;
        }
        requestedPeer = gatewayRequestId == null ? null : peer;
        requestedGateway = gwIp;
        requestedGateway6 = safeGw6;
        requestedInterface = iface;
        Intent intent = new Intent(VirtualDataEthService.ACTION_SET_P2P_GW);
        intent.putExtra(VirtualDataEthService.EXTRA_BT_ADDR, peer);
        intent.putExtra(VirtualDataEthService.EXTRA_REQUEST_ID, id);
        intent.setComponent(new ComponentName(
                "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataControlReceiver"));
        intent.putExtra(VirtualDataEthService.EXTRA_P2P_GW, gwIp != null ? gwIp : "");
        intent.putExtra(VirtualDataEthService.EXTRA_P2P_IFACE, iface != null ? iface : "");
        intent.putExtra(VirtualDataEthService.EXTRA_P2P_GW6, safeGw6);
        ctx.sendBroadcast(intent);
        Log.i(TAG, "Dispatched P2P_GW gw=" + gwIp
                + (safeGw6.isEmpty() ? "" : (" gw6=" + safeGw6)) + " iface=" + iface);
        host.publishTileState();
    }

    boolean isWifiEnabled() {
        Context ctx = host.getAppContext();
        if (ctx == null) return false;
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            return wm != null && wm.isWifiEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void startHighSpeedP2pFlow() {
        worker.removeCallbacks(p2pMonitorTask);
        p2pNegotiationAttempts = 0;
        if (p2pPausedForScreenOff || !masterP2pAvailable) return;
        if (isWifiEnabled()) {
            lastP2pRequestElapsed = SystemClock.elapsedRealtime();
            requestHighSpeedP2p();
            scheduleP2pEvaluation(1200L);
        }
    }

    private void queryP2pGoMacAndSwitch(String iface) {
        String mac = readPublishedP2pGoMac();
        if (mac == null) mac = getLocalP2pMac();
        if (!CompatSupport.isValidMac(mac)) {
            Log.i(TAG, "Wi-Fi P2P iface=" + iface + " is up, waiting for unredacted P2P GO MAC");
            return;
        }
        activateP2pChannelOnMaster(iface, mac);
    }

    private void activateP2pChannelOnMaster(String iface, String localMac) {
        if (!isSharingActive() || p2pPausedForScreenOff) return;
        if (!CompatSupport.isValidMac(localMac)) return;
        activeLocalP2pMac = localMac;
        long now = SystemClock.elapsedRealtime();
        if (now < bridgeRetryAfter) return;
        boolean needRetry = p2pChannelRequested && activeP2pGw == null
                && (now - p2pChannelRequestedElapsed > P2P_CHANNEL_RETRY_MS);
        if (!p2pChannelRequested || needRetry) {
            p2pChannelRequested = true;
            p2pChannelRequestedElapsed = now;
            Log.i(TAG, "Wi-Fi P2P ready iface=" + iface + " mac=" + localMac
                    + (needRetry ? " (retry)" : "")
                    + " -> switching phone VirtualDataMaster to Channel 1 (P2P)");
            host.sendDatashredPublish((short) 53, localMac.getBytes(StandardCharsets.UTF_8));
            host.sendDatashredPublish((short) 55, MiniProtobuf.encodeRemoteDataChlMacAddr(1, localMac));
            syncSlaveIpv6IfPresent(iface, localMac);
            host.sendDataChannelControl(1, true, false);
        }
    }

    private void syncSlaveIpv6IfPresent(String iface, String localMac) {
        List<String> ipv6Addrs = CompatSupport.getInterfaceIpv6Addrs(iface);
        if (ipv6Addrs.isEmpty()) return;
        byte[] macBytes = CompatSupport.parseMacBytes(localMac);
        host.sendDatashredPublish((short) 209, MiniProtobuf.encodeSlaveIpv6Sync(ipv6Addrs, macBytes));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void requestHighSpeedP2p() {
        long generation = ++requestGeneration;
        String peer = host.getPeerBtAddress();
        if (peer == null) return;
        ClassLoader cl = host.getAppClassLoader();
        if (cl == null) return;
        try {
            Class<?> connSvcCls = Class.forName(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.ConnectionService", false, cl);
            Object connSvc = connSvcCls.getMethod("create").invoke(null);
            CompletableFuture<?> fut = (CompletableFuture<?>) connSvcCls.getMethod("getAvailableDevices").invoke(connSvc);
            fut.thenAccept(obj -> worker.post(() -> {
                if (generation != requestGeneration || !peer.equalsIgnoreCase(host.getPeerBtAddress())
                        || !isSharingActive() || p2pPausedForScreenOff || !(obj instanceof List)) return;
                try {
                    Object phone = ScreenMirrorBridge.selectConnectedPhone((List<?>) obj, cl);
                    if (phone == null) {
                        Log.w(TAG, "requestHighSpeedP2p: no connected PHONE DisplayDevice");
                        return;
                    }
                    List<?> types = (List<?>) phone.getClass().getMethod("getConnectedTypes").invoke(phone);
                    Class<?> connTypeCls = Class.forName("com.oplus.pantaconnect.sdk.connection.ConnectionType", false, cl);
                    Object p2pEnum = Enum.valueOf((Class<Enum>) connTypeCls, "P2P");
                    if (types != null && types.contains(p2pEnum)) {
                        if (CompatSupport.findActiveP2pIface(true) != null) {
                            Log.i(TAG, "requestHighSpeedP2p: P2P already connected");
                            return;
                        }
                        Log.i(TAG, "requestHighSpeedP2p: P2P marked connected without local IPv4 iface; re-requesting");
                    }
                    Class<?> chTypeCls = Class.forName(
                            "com.oplus.pantaconnect.sdk.connectionservice.connection.ChannelType", false, cl);
                    Object logicalEnum = Enum.valueOf((Class<Enum>) chTypeCls, "CHANNEL_TYPE_LOGICAL");
                    Class<?> extArgsCls = Class.forName(
                            "com.oplus.pantaconnect.sdk.connectionservice.connection.OptionExtensionArgs", false, cl);
                    Object extArgs = extArgsCls.getConstructor(Boolean.class).newInstance(Boolean.FALSE);
                    Class<?> optsCls = Class.forName(
                            "com.oplus.pantaconnect.sdk.connectionservice.connection.GlobalDeviceConnectOptions", false, cl);
                    Constructor<?> optsCtor = optsCls.getConstructor(connTypeCls, chTypeCls, extArgsCls);
                    Object opts = optsCtor.newInstance(p2pEnum, logicalEnum, extArgs);

                    Class<?> wrapperCls = Class.forName("com.oplus.sdp.ta.i", false, cl);
                    Object wrapper = HookLookup.findSingletonGetter(wrapperCls, "g").invoke(null);
                    Class<?> devCls = Class.forName(
                            "com.oplus.pantaconnect.sdk.connectionservice.connection.DisplayDevice", false, cl);
                    wrapperCls.getMethod("d", devCls, optsCls).invoke(wrapper, phone, opts);
                    ownedPhone = phone;
                    Log.i(TAG, "Requested high-speed Wi-Fi P2P connection via PantaConnect SDK");
                } catch (Throwable error) {
                    Log.w(TAG, "requestHighSpeedP2p failed", error);
                }
            }));
        } catch (Throwable error) {
            Log.w(TAG, "Could not query DisplayDevice for high-speed P2P", error);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    void releaseHighSpeedP2pIfOwned() {
        if (ownedPhone == null || (host.isShareNetEnabled() && !p2pPausedForScreenOff)) return;
        ClassLoader cl = host.getAppClassLoader();
        if (cl == null) return;
        try {
            int castState = readCastState();
            if (castState != 0) {
                Log.i(TAG, "Keeping P2P alive because screen mirror/relay is active (state=" + castState + ")");
                return;
            }
            Class<?> connTypeCls = Class.forName("com.oplus.pantaconnect.sdk.connection.ConnectionType", false, cl);
            Object p2pEnum = Enum.valueOf((Class<Enum>) connTypeCls, "P2P");
            Class<?> optsCls = Class.forName(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.GlobalDeviceConnectOptions", false, cl);
            Object opts = optsCls.getConstructor(connTypeCls).newInstance(p2pEnum);
            Class<?> wrapperCls = Class.forName("com.oplus.sdp.ta.i", false, cl);
            Object wrapper = HookLookup.findSingletonGetter(wrapperCls, "g").invoke(null);
            Class<?> devCls = Class.forName(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.DisplayDevice", false, cl);
            wrapperCls.getMethod("e", devCls, optsCls).invoke(wrapper, ownedPhone, opts);
            ownedPhone = null;
            Log.i(TAG, "Released VirtualComm-owned Wi-Fi P2P connection");
        } catch (Throwable error) {
            Log.w(TAG, "Could not release high-speed P2P", error);
        }
    }

    private int readCastState() {
        ClassLoader cl = host.getAppClassLoader();
        if (cl == null) return 0;
        try {
            Class<?> globalCls = Class.forName("com.oplus.sdp.ub.u", false, cl);
            return globalCls.getField("d").getInt(null);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private String readPublishedP2pGoMac() {
        String mac = CompatSupport.getGlobalSetting(host.getAppContext(), CompatPrefs.KEY_P2P_GO_MAC);
        return CompatSupport.isValidMac(mac) ? mac : null;
    }

    static String getLocalP2pMac() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                String name = ni.getName();
                if (name != null && name.startsWith("p2p")) {
                    byte[] hw = ni.getHardwareAddress();
                    if (hw != null && hw.length == 6) {
                        return String.format("%02x:%02x:%02x:%02x:%02x:%02x",
                                hw[0] & 0xFF, hw[1] & 0xFF, hw[2] & 0xFF,
                                hw[3] & 0xFF, hw[4] & 0xFF, hw[5] & 0xFF);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "02:00:00:00:00:00";
    }
}

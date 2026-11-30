package local.tabs9.opluscompat;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Orchestrates the ColorOS VirtualComm (OAF app:virtualcomm:1.0) and VirtualData ("datashred")
 * control plane inside com.oplus.padconnect so Tab S9 can interoperate with an unmodified
 * OnePlus/OPPO phone for Communication Sharing (5G Network Sharing).
 */
final class VirtualCommBridge {
    private static final String TAG = "TabS9VComm";
    private static final String PREFS = "tabs9_vcomm_state";
    private static final String KEY_SIM_LOAD = "VCOMM_SIM_LOAD_STATE";
    private static final String KEY_SHARE_NET_SHORTCUT = "VCOMM_SHARE_NETWORK_SHORTCUT";

    private static final long[] RECONNECT_BACKOFF_MS = {3000L, 8000L, 20000L, 45000L, 60000L};
    private static final long P2P_NEGOTIATING_CHECK_MS = 2500L;
    private static final int MAX_P2P_NEGOTIATION_CHECKS = 6;
    private static final long P2P_REQUEST_COOLDOWN_MS = 15000L;
    private static final long P2P_CHANNEL_RETRY_MS = 10000L;

    private static final VirtualCommBridge INSTANCE = new VirtualCommBridge();

    private final HandlerThread workerThread;
    private final Handler worker;
    private final AtomicInteger frameSerial = new AtomicInteger(1);
    private final AtomicInteger dcpSerial = new AtomicInteger(0);
    private final AtomicInteger dmtpAdditional = new AtomicInteger(1);
    private final AtomicBoolean networkListenersRegistered = new AtomicBoolean();
    private final AtomicBoolean bridgeReceiverRegistered = new AtomicBoolean();
    private final AtomicBoolean tileReceiverRegistered = new AtomicBoolean();
    private final Object ethBindLock = new Object();
    private ServiceConnection ethBinding;

    private volatile Context appContext;
    private volatile ClassLoader appClassLoader;
    private volatile Method agentEnsureStarted;
    private volatile Method agentSendStatic;
    private volatile boolean oafConnected;
    private volatile int protocolVersion = 1;
    private volatile boolean handshakeDone;
    private volatile boolean peerDataShared;
    private volatile boolean peerCallShared;
    private volatile boolean peerSmsShared;
    private volatile boolean dataCtrlReady;
    private volatile byte remoteDataVer = 15;
    private volatile byte datashredTopicId = VirtualCommProtocol.TOPIC_DATASHRED;
    private volatile short datashredConnId = 8;
    private volatile boolean datashredIdsLearned;
    private volatile int defaultDataSlotId = 0;
    private volatile boolean shareNetEnabled;
    private volatile boolean lastPublishedSimLoad;
    private Runnable pendingUseNetStatusPublish;
    private volatile String remoteP2pMac;
    private volatile String peerBtAddress;
    private volatile boolean p2pRequestedByVcomm;
    private volatile boolean p2pChannelRequested;
    private volatile String activeP2pIface;
    private volatile String activeLocalP2pMac;
    private volatile String activeP2pGw;
    private volatile long lastP2pRequestElapsed;
    private volatile long p2pChannelRequestedElapsed;
    private String gatewayRequestId;
    private String requestedGateway;
    private String requestedInterface;
    private String requestedPeer;
    private long bridgeRetryAfter;

    // Last received MasterSlaveNetworkInfoUpdate values
    private volatile String masterDataChannelAddr;
    private volatile String masterDataChannelAddrV6;
    private volatile int masterCellularMtu;
    private volatile int masterDataChannelMtu;
    private volatile List<String> masterDnses = Collections.emptyList();

    private short lastRecvDcpSerial = -1;
    private int reconnectAttempt = 0;
    private int p2pNegotiationAttempts = 0;

    private final Runnable p2pMonitorTask = this::evaluateP2pState;

    private void evaluateP2pState() {
        if (!shareNetEnabled || !oafConnected || !dataCtrlReady) {
            p2pNegotiationAttempts = 0;
            return;
        }
        String iface = CompatSupport.findActiveP2pIface(true);
        long now = SystemClock.elapsedRealtime();
        if (iface != null) {
            activeP2pIface = iface;
            if (p2pChannelRequested && activeP2pGw != null) {
                // Steady state: rely purely on P2P/Wi-Fi/network callbacks (zero periodic polling).
                p2pNegotiationAttempts = 0;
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
        if (!isWifiEnabled()) {
            // Wi-Fi is off: wait passively for WIFI_STATE_CHANGED_ACTION (zero periodic polling).
            p2pNegotiationAttempts = 0;
            return;
        }
        if (now - lastP2pRequestElapsed > P2P_REQUEST_COOLDOWN_MS && p2pNegotiationAttempts == 0) {
            lastP2pRequestElapsed = now;
            requestHighSpeedP2p();
        }
        if (p2pNegotiationAttempts < MAX_P2P_NEGOTIATION_CHECKS) {
            p2pNegotiationAttempts++;
            scheduleP2pEvaluation(P2P_NEGOTIATING_CHECK_MS);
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
        dispatchP2pGateway("", "");
        sendDataChannelControl(2, true, false);
    }

    private final Runnable verifyFallbackTask = () -> {
        if (oafConnected && !handshakeDone) {
            Log.i(TAG, "No handshake received within 2s, sending SYSTEM_MSG_VERIFY_REQ (-901)");
            sendDmtpFrame((byte) 1, (byte) 1, (byte) 2, (short) 0, (short) -901, new byte[]{0});
        }
    };

    /**
     * Bounded exponential-backoff OAF discovery trigger. Stops immediately once connected
     * or after RECONNECT_BACKOFF_MS is exhausted so an idle disconnected tablet does not
     * wake the CPU every few seconds; future connections re-arm it via PadConnect state hooks.
     */
    private final Runnable reconnectPollTask = new Runnable() {
        @Override
        public void run() {
            Context ctx = appContext;
            if (ctx == null || oafConnected) {
                reconnectAttempt = 0;
                return;
            }
            callAgentEnsureStarted(ctx);
            if (reconnectAttempt < RECONNECT_BACKOFF_MS.length) {
                long delay = RECONNECT_BACKOFF_MS[reconnectAttempt++];
                worker.postDelayed(this, delay);
            }
        }
    };

    private VirtualCommBridge() {
        workerThread = new HandlerThread("TabS9-VirtualComm");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
    }

    static VirtualCommBridge getInstance() {
        return INSTANCE;
    }

    void installInPadConnect(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        this.appClassLoader = loader;
        VirtualCommOafXml.installInPadConnect(module, loader);
        hookPadConnectVirtualCommApis(module, loader);
        hookSettingsGlobalForVcomm(module);
        hookPadConnectStartup(module, loader);
        Log.i(TAG, "Installed VirtualComm + VirtualData bridge in com.oplus.padconnect");
    }

    private void ensureAgentBound() {
        if (agentEnsureStarted != null && agentSendStatic != null) return;
        ClassLoader cl = appClassLoader;
        if (cl == null) return;
        try {
            Class<?> cls = Class.forName("local.tabs9.opluscompat.VirtualCommAgent", true, cl);
            Method setCb = cls.getMethod("setCallbacks", Consumer.class, IntConsumer.class, Consumer.class);
            Consumer<Object[]> onConn = info -> onOafConnected(
                    ((Long) info[0]).longValue(),
                    ((Integer) info[1]).intValue(),
                    (String) info[2]);
            IntConsumer onDisc = this::onOafDisconnected;
            Consumer<byte[]> onFrame = this::onRawFrame;
            setCb.invoke(null, onConn, onDisc, onFrame);
            agentEnsureStarted = cls.getMethod("ensureStarted", Context.class);
            agentSendStatic = cls.getMethod("sendStatic", byte[].class);
            Log.i(TAG, "Bound VirtualCommAgent in PadConnect ClassLoader");
        } catch (Throwable error) {
            Log.w(TAG, "Failed to bind VirtualCommAgent in PadConnect ClassLoader", error);
        }
    }

    private void callAgentEnsureStarted(Context ctx) {
        ensureAgentBound();
        Method m = agentEnsureStarted;
        if (m == null || ctx == null) return;
        try {
            m.invoke(null, ctx);
        } catch (Throwable error) {
            Log.w(TAG, "VirtualCommAgent.ensureStarted threw", error);
        }
    }

    private boolean sendViaAgent(byte[] data) {
        Method m = agentSendStatic;
        if (m == null || data == null) return false;
        try {
            return Boolean.TRUE.equals(m.invoke(null, (Object) data));
        } catch (Throwable error) {
            Log.w(TAG, "VirtualCommAgent.sendStatic threw", error);
            return false;
        }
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
                    Log.w(TAG, "Failed to init VirtualCommBridge from PadConnectApplication", error);
                }
                return res;
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook PadConnectApplication.onCreate", error);
        }

        // Trigger findPeerAgents or P2P re-evaluation immediately when PadConnect updates link state.
        try {
            Class<?> globalState = Class.forName("com.oplus.sdp.ub.u", false, loader);
            for (Method m : globalState.getDeclaredMethods()) {
                if ("j".equals(m.getName()) || "q".equals(m.getName())) {
                    module.hook(m).intercept(chain -> {
                        Object res = chain.proceed();
                        triggerConnectSoon(1500L);
                        return res;
                    });
                } else if ("M".equals(m.getName())
                        && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == boolean.class) {
                    module.hook(m).intercept(chain -> {
                        Object res = chain.proceed();
                        boolean p2pUp = Boolean.TRUE.equals(chain.getArg(0));
                        onPadConnectP2pStateChanged(p2pUp);
                        return res;
                    });
                }
            }
        } catch (ReflectiveOperationException ignored) {}
    }

    private void onPadConnectP2pStateChanged(boolean p2pUp) {
        if (!shareNetEnabled || !oafConnected || !dataCtrlReady) return;
        worker.post(() -> {
            if (!shareNetEnabled || !oafConnected || !dataCtrlReady) return;
            p2pNegotiationAttempts = 0;
            scheduleP2pEvaluation(p2pUp ? 300L : 0L);
        });
    }

    private void initContext(Context ctx) {
        if (ctx == null) return;
        appContext = ctx.getApplicationContext();
        shareNetEnabled = false;
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_SHARE_NET_SHORTCUT, 0).apply();
        ensureNetworkEventListeners(appContext);
        ensureBridgeFailedReceiver(appContext);
        ensureTileCommandReceiver(appContext);
        stopDataService();
        publishTileState();
        scheduleBoundedReconnect(3000L);
        Log.i(TAG, "VirtualCommBridge initialized, shareNetEnabled=" + shareNetEnabled);
    }

    private void ensureTileCommandReceiver(Context ctx) {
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
                        publishTileState();
                        return;
                    }
                    if (CommShareTileService.ACTION_VCOMM_TOGGLE.equals(action)) {
                        boolean target = intent.hasExtra(CommShareTileService.EXTRA_ENABLE)
                                ? intent.getBooleanExtra(CommShareTileService.EXTRA_ENABLE, !shareNetEnabled)
                                : !shareNetEnabled;
                        if (target && (!oafConnected || !handshakeDone || !peerDataShared)) {
                            Log.i(TAG, "QS tile toggle ON ignored: phone not ready for Communication Sharing");
                            if (!oafConnected) triggerConnectSoon(100L);
                            publishTileState();
                            return;
                        }
                        onUserToggleShareNetwork(target, false);
                        notifyPadConnectDeviceCardUpdate();
                    }
                }
            }, filter, "com.oplus.permission.safe.CONNECTIVITY", null, Context.RECEIVER_EXPORTED);
        } catch (Throwable error) {
            tileReceiverRegistered.set(false);
            Log.w(TAG, "Could not register QS tile command receiver", error);
        }
    }

    private void publishTileState() {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            Intent state = new Intent(CommShareTileService.ACTION_VCOMM_STATE);
            state.setComponent(new ComponentName(
                    "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataControlReceiver"));
            boolean ready = oafConnected && handshakeDone && peerDataShared;
            boolean p2p = activeP2pGw != null && !activeP2pGw.isEmpty();
            state.putExtra(CommShareTileService.EXTRA_OAF_CONNECTED, oafConnected);
            state.putExtra(CommShareTileService.EXTRA_READY, ready);
            state.putExtra(CommShareTileService.EXTRA_SHARING, shareNetEnabled);
            state.putExtra(CommShareTileService.EXTRA_P2P, p2p);
            ctx.sendBroadcast(state);
        } catch (Throwable error) {
            Log.w(TAG, "Could not publish VirtualComm state to QS tile", error);
        }
    }

    private void ensureBridgeFailedReceiver(Context ctx) {
        if (!bridgeReceiverRegistered.compareAndSet(false, true)) return;
        try {
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String id = intent.getStringExtra(VirtualDataEthService.EXTRA_REQUEST_ID);
                    worker.post(() -> {
                        if (id == null || !id.equals(gatewayRequestId) || !shareNetEnabled || !oafConnected) return;
                        bridgeRetryAfter = SystemClock.elapsedRealtime() + 30000L;
                        p2pNegotiationAttempts = 0;
                        p2pChannelRequested = false;
                        activeP2pGw = null;
                        dispatchP2pGateway("", "");
                        sendShareConfirmAndRequestChannel(2);
                        scheduleP2pEvaluation(30500L);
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
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
            filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                        int state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN);
                        if (state == WifiManager.WIFI_STATE_ENABLED) {
                            worker.post(() -> {
                                if (oafConnected && dataCtrlReady) {
                                    sendRemoteConfigStatusUpdate();
                                    if (shareNetEnabled) {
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
                                if (oafConnected && dataCtrlReady) {
                                    handleP2pInterfaceLost();
                                    sendRemoteConfigStatusUpdate();
                                }
                            });
                        }
                    } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)
                            || WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
                        worker.post(() -> {
                            if (!shareNetEnabled || !oafConnected || !dataCtrlReady) return;
                            p2pNegotiationAttempts = 0;
                            scheduleP2pEvaluation(150L);
                        });
                    }
                }
            }, filter, Context.RECEIVER_EXPORTED);
        } catch (Throwable error) {
            networkListenersRegistered.set(false);
            Log.w(TAG, "Could not register Wi-Fi/P2P state receiver", error);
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
        if (!shareNetEnabled || !oafConnected || !dataCtrlReady) return;
        if (p2pChannelRequested && activeP2pGw != null) {
            if (CompatSupport.findActiveP2pIface(true) == null) {
                handleP2pInterfaceLost();
            }
            return;
        }
        p2pNegotiationAttempts = 0;
        scheduleP2pEvaluation(200L);
    }

    private void scheduleBoundedReconnect(long initialDelayMs) {
        worker.post(() -> {
            if (oafConnected) return;
            reconnectAttempt = 0;
            worker.removeCallbacks(reconnectPollTask);
            worker.postDelayed(reconnectPollTask, initialDelayMs);
        });
    }

    void triggerConnectSoon(long delayMs) {
        scheduleBoundedReconnect(delayMs);
    }

    private void hookPadConnectVirtualCommApis(LinkerCompat module, ClassLoader loader)
            throws ReflectiveOperationException {
        // Keep SystemUtils.h() false because it gates the separate com.oplus.wirelesssettings
        // settings activity which does not exist on Samsung One UI.
        Class<?> systemUtils = Class.forName("com.oplus.sdp.ub.i0", false, loader);
        Method isVcommSettingsSupported = systemUtils.getDeclaredMethod("h", Context.class);
        if (isVcommSettingsSupported.getReturnType() == boolean.class) {
            module.hook(isVcommSettingsSupported).intercept(chain -> false);
        }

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

    private void hookSettingsGlobalForVcomm(LinkerCompat module) throws ReflectiveOperationException {
        Method getIntDef = Settings.Global.class.getMethod(
                "getInt", ContentResolver.class, String.class, int.class);
        module.hook(getIntDef).intercept(chain -> {
            String key = (String) chain.getArg(1);
            if (KEY_SIM_LOAD.equals(key)) {
                return (handshakeDone && peerDataShared) ? 1 : 0;
            }
            if (KEY_SHARE_NET_SHORTCUT.equals(key)) {
                return shareNetEnabled ? 1 : 0;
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
                onUserToggleShareNetwork(val == 1);
            }
            return true;
        });
    }

    private void onUserToggleShareNetwork(boolean enabled) {
        onUserToggleShareNetwork(enabled, true);
    }

    private void onUserToggleShareNetwork(boolean enabled, boolean fromForegroundUi) {
        Log.i(TAG, "User toggled Use Phone Network -> " + enabled + " (fgUi=" + fromForegroundUi + ")");
        shareNetEnabled = enabled;
        Context ctx = appContext;
        if (ctx != null) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(KEY_SHARE_NET_SHORTCUT, enabled ? 1 : 0).apply();
        }
        publishTileState();
        syncPadConnectUseNetStatus(enabled);
        worker.post(() -> {
            bridgeRetryAfter = 0L;
            if (!oafConnected) {
                if (enabled) triggerConnectSoon(100L);
                else stopDataService();
                publishTileState();
                return;
            }
            if (dataCtrlReady) {
                sendRemoteConfigStatusUpdate();
                if (enabled) {
                    p2pChannelRequested = false;
                    activeP2pGw = null;
                    sendShareConfirmAndRequestChannel(2);
                    scheduleDataStart(250L, fromForegroundUi);
                    startHighSpeedP2pFlow();
                } else {
                    worker.removeCallbacks(p2pMonitorTask);
                    boolean hadP2p = p2pChannelRequested || activeP2pGw != null;
                    p2pChannelRequested = false;
                    activeP2pGw = null;
                    activeP2pIface = null;
                    dispatchP2pGateway("", "");
                    stopDataService();
                    if (hadP2p) {
                        sendDataChannelControl(1, false, true);
                    }
                    sendDataChannelControl(2, false, true);
                    sendDatashredPublish((short) 206, new byte[0]);
                    sendShareDataChange(false, "user_off");
                    releaseHighSpeedP2pIfOwned();
                }
            } else if (!enabled) {
                worker.removeCallbacks(p2pMonitorTask);
                dispatchP2pGateway("", "");
                stopDataService();
                releaseHighSpeedP2pIfOwned();
            }
            publishTileState();
        });
    }

    private void sendPadConnectLocalBroadcast(String action) {
        Context ctx = appContext;
        ClassLoader cl = appClassLoader;
        if (ctx == null || cl == null || action == null) return;
        try {
            Class<?> lbm = Class.forName("com.oplus.sdp.g1.a", false, cl);
            Object inst = lbm.getMethod("a", Context.class).invoke(null, ctx);
            lbm.getMethod("c", Intent.class).invoke(inst, new Intent(action));
        } catch (Throwable ignored) {}
    }

    private void publishPadConnectDataBus(String methodName, String value) {
        ClassLoader cl = appClassLoader;
        if (cl == null) return;
        try {
            Class<?> pubCls = Class.forName("com.oplus.sdp.ra.p", false, cl);
            Object pub = pubCls.getMethod("e").invoke(null);
            if (pub != null) {
                pubCls.getMethod(methodName, String.class).invoke(pub, value);
                Log.i(TAG, "Published PadConnect DataBus " + methodName + "(" + value + ")");
            }
        } catch (Throwable error) {
            Log.w(TAG, "Failed to publish PadConnect DataBus " + methodName + "(" + value + ")", error);
        }
    }

    private void syncPadConnectUseNetStatus(boolean enabled) {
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

    private void syncPadConnectSimLoadState() {
        boolean simLoad = handshakeDone && peerDataShared;
        if (simLoad == lastPublishedSimLoad) return;
        lastPublishedSimLoad = simLoad;
        sendPadConnectLocalBroadcast("use_net_enable_status");
        publishPadConnectDataBus("h", simLoad ? "1" : "0");
    }

    private void notifyPadConnectDeviceCardUpdate() {
        sendPadConnectLocalBroadcast("bd_update_device");
    }

    private void scheduleDataStart(long delayMs, boolean fromForegroundUi) {
        worker.postDelayed(() -> {
            if (!shareNetEnabled || !oafConnected || peerBtAddress == null || peerBtAddress.isEmpty()) {
                return;
            }
            Context ctx = appContext;
            if (ctx == null) return;
            bindEthServiceKeepAlive(ctx);
            List<String> dns = masterDnses;
            int mtu = (masterCellularMtu > 0 && masterDataChannelMtu > 0)
                    ? Math.min(masterCellularMtu, masterDataChannelMtu) : 1400;

            if (fromForegroundUi) {
                Intent consent = new Intent();
                consent.setComponent(new ComponentName(
                        "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataPermissionActivity"));
                consent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                consent.putExtra(VirtualDataEthService.EXTRA_BT_ADDR, peerBtAddress);
                if (dns != null && !dns.isEmpty()) {
                    consent.putExtra(VirtualDataEthService.EXTRA_DNS, dns.toArray(new String[0]));
                }
                consent.putExtra(VirtualDataEthService.EXTRA_MTU, mtu);
                try {
                    ctx.startActivity(consent);
                    Log.i(TAG, "Launched VirtualDataPermissionActivity btAddr=" + peerBtAddress + " mtu=" + mtu);
                    return;
                } catch (Throwable error) {
                    Log.w(TAG, "Direct permission activity launch failed; falling back to broadcast", error);
                }
            }

            Intent intent = new Intent(VirtualDataEthService.ACTION_START);
            intent.setComponent(new ComponentName(
                    "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataControlReceiver"));
            intent.putExtra(VirtualDataEthService.EXTRA_BT_ADDR, peerBtAddress);
            if (dns != null && !dns.isEmpty()) {
                intent.putExtra(VirtualDataEthService.EXTRA_DNS, dns.toArray(new String[0]));
            }
            intent.putExtra(VirtualDataEthService.EXTRA_MTU, mtu);
            ctx.sendBroadcast(intent);
            if (gatewayRequestId != null && peerBtAddress.equalsIgnoreCase(requestedPeer)
                    && activeP2pGw != null && activeP2pIface != null) {
                dispatchP2pGateway(activeP2pGw, activeP2pIface);
            }
            Log.i(TAG, "Dispatched START to VirtualDataControlReceiver btAddr=" + peerBtAddress + " mtu=" + mtu);
        }, delayMs);
    }

    private void bindEthServiceKeepAlive(Context ctx) {
        synchronized (ethBindLock) {
            if (ethBinding != null) return;
            Intent bind = new Intent().setComponent(new ComponentName(
                    "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataEthService"));
            ServiceConnection connection = new ServiceConnection() {
                private boolean disconnected;

                @Override public void onServiceDisconnected(ComponentName name) {
                    disconnected = true;
                }

                @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                    if (disconnected) {
                        disconnected = false;
                        restoreSharing(this, false);
                    }
                }

                @Override public void onBindingDied(ComponentName name) {
                    restoreSharing(this, true);
                }
            };
            try {
                if (ctx.bindService(bind, connection, Context.BIND_AUTO_CREATE)) ethBinding = connection;
            } catch (Throwable error) {
                Log.w(TAG, "Could not bind VirtualDataEthService keep-alive", error);
            }
        }
    }

    private void restoreSharing(ServiceConnection connection, boolean bindingDied) {
        worker.post(() -> {
            synchronized (ethBindLock) {
                if (ethBinding != connection) return;
                if (bindingDied) unbindEthServiceKeepAlive(appContext);
            }
            if (shareNetEnabled && oafConnected && dataCtrlReady) scheduleDataStart(0L, false);
        });
    }

    private void unbindEthServiceKeepAlive(Context ctx) {
        synchronized (ethBindLock) {
            ServiceConnection connection = ethBinding;
            if (connection == null) return;
            ethBinding = null;
            try {
                ctx.unbindService(connection);
            } catch (Throwable ignored) {}
        }
    }

    private void stopDataService() {
        Context ctx = appContext;
        if (ctx == null) return;
        Intent intent = new Intent(VirtualDataEthService.ACTION_STOP);
        intent.setComponent(new ComponentName(
                "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataControlReceiver"));
        ctx.sendBroadcast(intent);
        unbindEthServiceKeepAlive(ctx);
        Log.i(TAG, "Dispatched STOP to VirtualDataControlReceiver");
    }

    private void dispatchP2pGateway(String gwIp, String iface) {
        Context ctx = appContext;
        if (ctx == null) return;
        String peer = peerBtAddress;
        String id = gatewayRequestId;
        if (gwIp == null || gwIp.isEmpty()) {
            peer = requestedPeer;
            gatewayRequestId = null;
        } else {
            if (id == null || !gwIp.equals(requestedGateway) || !iface.equals(requestedInterface)
                    || peer == null || !peer.equalsIgnoreCase(requestedPeer)) {
                id = java.util.UUID.randomUUID().toString();
            }
            gatewayRequestId = id;
        }
        requestedPeer = gatewayRequestId == null ? null : peer;
        requestedGateway = gwIp;
        requestedInterface = iface;
        Intent intent = new Intent(VirtualDataEthService.ACTION_SET_P2P_GW);
        intent.putExtra(VirtualDataEthService.EXTRA_BT_ADDR, peer);
        intent.putExtra(VirtualDataEthService.EXTRA_REQUEST_ID, id);
        intent.setComponent(new ComponentName(
                "local.tabs9.opluscompat", "local.tabs9.opluscompat.VirtualDataControlReceiver"));
        intent.putExtra(VirtualDataEthService.EXTRA_P2P_GW, gwIp != null ? gwIp : "");
        intent.putExtra(VirtualDataEthService.EXTRA_P2P_IFACE, iface != null ? iface : "");
        ctx.sendBroadcast(intent);
        Log.i(TAG, "Dispatched P2P_GW gw=" + gwIp + " iface=" + iface);
        publishTileState();
    }

    private boolean isWifiEnabled() {
        Context ctx = appContext;
        if (ctx == null) return false;
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            return wm != null && wm.isWifiEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void requestHighSpeedP2p() {
        ClassLoader cl = appClassLoader;
        if (cl == null) return;
        try {
            Class<?> connSvcCls = Class.forName(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.ConnectionService", false, cl);
            Object connSvc = connSvcCls.getMethod("create").invoke(null);
            CompletableFuture<?> fut = (CompletableFuture<?>) connSvcCls.getMethod("getAvailableDevices").invoke(connSvc);
            fut.thenAccept(obj -> worker.post(() -> {
                if (!shareNetEnabled || !(obj instanceof List)) return;
                try {
                    Object phone = findConnectedPhoneDevice((List<?>) obj, cl);
                    if (phone == null) {
                        Log.w(TAG, "requestHighSpeedP2p: no connected PHONE DisplayDevice");
                        return;
                    }
                    List<?> types = (List<?>) phone.getClass().getMethod("getConnectedTypes").invoke(phone);
                    Class<?> connTypeCls = Class.forName("com.oplus.pantaconnect.sdk.connection.ConnectionType", false, cl);
                    Object p2pEnum = Enum.valueOf((Class<Enum>) connTypeCls, "P2P");
                    if (types != null && types.contains(p2pEnum)) {
                        Log.i(TAG, "requestHighSpeedP2p: P2P already connected");
                        return;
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
                    Object wrapper = wrapperCls.getMethod("g").invoke(null);
                    Class<?> devCls = Class.forName(
                            "com.oplus.pantaconnect.sdk.connectionservice.connection.DisplayDevice", false, cl);
                    wrapperCls.getMethod("d", devCls, optsCls).invoke(wrapper, phone, opts);
                    p2pRequestedByVcomm = true;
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
    private void releaseHighSpeedP2pIfOwned() {
        if (!p2pRequestedByVcomm) return;
        p2pRequestedByVcomm = false;
        ClassLoader cl = appClassLoader;
        if (cl == null) return;
        try {
            Class<?> globalCls = Class.forName("com.oplus.sdp.ub.u", false, cl);
            int castState = globalCls.getField("d").getInt(null);
            if (castState != 0) {
                Log.i(TAG, "Keeping P2P alive because screen mirror/relay is active (state=" + castState + ")");
                return;
            }
            Class<?> connSvcCls = Class.forName(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.ConnectionService", false, cl);
            Object connSvc = connSvcCls.getMethod("create").invoke(null);
            CompletableFuture<?> fut = (CompletableFuture<?>) connSvcCls.getMethod("getAvailableDevices").invoke(connSvc);
            fut.thenAccept(obj -> worker.post(() -> {
                if (!(obj instanceof List)) return;
                try {
                    Object phone = findConnectedPhoneDevice((List<?>) obj, cl);
                    if (phone == null) return;
                    Class<?> connTypeCls = Class.forName("com.oplus.pantaconnect.sdk.connection.ConnectionType", false, cl);
                    Object p2pEnum = Enum.valueOf((Class<Enum>) connTypeCls, "P2P");
                    Class<?> optsCls = Class.forName(
                            "com.oplus.pantaconnect.sdk.connectionservice.connection.GlobalDeviceConnectOptions", false, cl);
                    Object opts = optsCls.getConstructor(connTypeCls).newInstance(p2pEnum);
                    Class<?> wrapperCls = Class.forName("com.oplus.sdp.ta.i", false, cl);
                    Object wrapper = wrapperCls.getMethod("g").invoke(null);
                    Class<?> devCls = Class.forName(
                            "com.oplus.pantaconnect.sdk.connectionservice.connection.DisplayDevice", false, cl);
                    wrapperCls.getMethod("e", devCls, optsCls).invoke(wrapper, phone, opts);
                    Log.i(TAG, "Released VirtualComm-owned Wi-Fi P2P connection");
                } catch (Throwable error) {
                    Log.w(TAG, "releaseHighSpeedP2pIfOwned failed", error);
                }
            }));
        } catch (Throwable error) {
            Log.w(TAG, "Could not release high-speed P2P", error);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object findConnectedPhoneDevice(List<?> devices, ClassLoader cl) {
        try {
            Class<?> devTypeCls = Class.forName("com.oplus.pantaconnect.sdk.DeviceType", false, cl);
            Object phoneEnum = Enum.valueOf((Class<Enum>) devTypeCls, "PHONE");
            Class<?> devStateCls = Class.forName(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.DeviceState", false, cl);
            Object connEnum = Enum.valueOf((Class<Enum>) devStateCls, "CONNECTED");
            for (Object d : devices) {
                if (d == null) continue;
                Object type = d.getClass().getMethod("getDeviceType").invoke(d);
                Object state = d.getClass().getMethod("getDeviceState").invoke(d);
                if (phoneEnum.equals(type) && connEnum.equals(state)) {
                    return d;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private String readPublishedP2pGoMac() {
        String mac = CompatSupport.getGlobalSetting(appContext, CompatPrefs.KEY_P2P_GO_MAC);
        return CompatSupport.isValidMac(mac) ? mac : null;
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

    private void startHighSpeedP2pFlow() {
        worker.removeCallbacks(p2pMonitorTask);
        p2pNegotiationAttempts = 0;
        if (isWifiEnabled()) {
            lastP2pRequestElapsed = SystemClock.elapsedRealtime();
            requestHighSpeedP2p();
            scheduleP2pEvaluation(1200L);
        }
    }

    private void activateP2pChannelOnMaster(String iface, String localMac) {
        if (!shareNetEnabled || !oafConnected || !dataCtrlReady) return;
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
            sendDatashredPublish((short) 53, localMac.getBytes(StandardCharsets.UTF_8));
            sendDatashredPublish((short) 55, MiniProtobuf.encodeRemoteDataChlMacAddr(1, localMac));
            sendDataChannelControl(1, true, false);
        }
    }

    void onOafConnected(long accId, int transportType, String peerAddr) {
        worker.post(() -> {
            worker.removeCallbacks(reconnectPollTask);
            reconnectAttempt = 0;
            if (transportType == 2 && peerAddr != null && peerAddr.contains(":")) {
                this.peerBtAddress = peerAddr;
            }
            if (this.oafConnected && this.handshakeDone) {
                Log.i(TAG, "Secondary OAF transport connected accId=" + accId
                        + " transport=" + transportType + " peerAddr=" + peerAddr);
                if (transportType == 1 && shareNetEnabled && dataCtrlReady) {
                    p2pNegotiationAttempts = 0;
                    scheduleP2pEvaluation(300L);
                }
                return;
            }
            this.oafConnected = true;
            this.protocolVersion = 1;
            this.handshakeDone = false;
            this.dataCtrlReady = false;
            this.dcpSerial.set(0);
            this.lastRecvDcpSerial = -1;
            Log.i(TAG, "OAF connected accId=" + accId + " transport=" + transportType
                    + " peerAddr=" + peerAddr + "; waiting for phone version/handshake");
            worker.removeCallbacks(verifyFallbackTask);
            worker.postDelayed(verifyFallbackTask, 2000L);
            publishTileState();
            ScreenMirrorBridge.getInstance().refreshConnectionAsync();
        });
    }

    void onOafDisconnected(int errorCode) {
        worker.post(() -> {
            Log.i(TAG, "OAF disconnected code=" + errorCode);
            ScreenMirrorBridge.getInstance().refreshConnectionAsync();
            oafConnected = false;
            handshakeDone = false;
            dataCtrlReady = false;
            peerDataShared = false;
            peerCallShared = false;
            peerSmsShared = false;
            datashredIdsLearned = false;
            datashredTopicId = VirtualCommProtocol.TOPIC_DATASHRED;
            datashredConnId = 8;
            remoteP2pMac = null;
            peerBtAddress = null;
            bridgeRetryAfter = 0;
            p2pNegotiationAttempts = 0;
            p2pRequestedByVcomm = false;
            p2pChannelRequested = false;
            activeP2pGw = null;
            activeP2pIface = null;
            masterDataChannelAddr = null;
            masterDataChannelAddrV6 = null;
            masterDnses = Collections.emptyList();
            worker.removeCallbacks(verifyFallbackTask);
            worker.removeCallbacks(p2pMonitorTask);
            dispatchP2pGateway("", "");
            stopDataService();
            syncPadConnectSimLoadState();
            notifyPadConnectDeviceCardUpdate();
            publishTileState();
        });
    }

    void onRawFrame(byte[] data) {
        worker.post(() -> {
            if (data == null || data.length == 0) return;
            try {
                handleFrame(data);
            } catch (IllegalArgumentException malformed) {
                Log.w(TAG, "Dropped invalid control frame: " + malformed.getMessage());
            }
        });
    }

    private void handleFrame(byte[] data) {
        byte magic = data[0];
        if (magic == VirtualCommProtocol.MAGIC_DMTP_FRAME) {
            handleDmtpFrame(data);
        } else if (magic == VirtualCommProtocol.MAGIC_DC_PACKAGE) {
            handleDcPackage(data);
        } else {
            Log.w(TAG, "Unknown frame magic=" + (magic & 0xFF) + " len=" + data.length);
        }
    }

    // ==================== Layer 1: DmtpFrame (0x55) Handshake ====================

    private void handleDmtpFrame(byte[] raw) {
        VirtualCommProtocol.DmtpFrame frame = VirtualCommProtocol.parseDmtpFrame(raw);
        if (frame == null) return;

        Log.i(TAG, "RX DmtpFrame topic=" + frame.topicId + " biz=" + frame.businessId
                + " type=" + frame.msgType + " reply=" + frame.reply + " serial=" + frame.serial
                + " msgId=" + frame.msgId + " len=" + frame.payload.length
                + " hex=" + CompatSupport.toHex(frame.payload, false, 24));

        if (frame.msgId == -1) {
            byte peerVer = frame.payload.length > 0 ? frame.payload[0] : 1;
            protocolVersion = (peerVer >= 2) ? 2 : 1;
            Log.i(TAG, "Phone requested DMTP version=" + peerVer + " -> responding version=" + protocolVersion);
            sendDmtpFrame((byte) 1, (byte) 1, (byte) 2, (short) 0, (short) -2,
                    new byte[]{(byte) protocolVersion});
        } else if (frame.msgId == -900) {
            byte ok = frame.payload.length > 0 ? frame.payload[0] : 0;
            Log.i(TAG, "Phone verify response=" + ok);
        } else if (frame.msgId == -997) {
            worker.removeCallbacks(verifyFallbackTask);
            applyPeerCapability(frame.payload);
            byte[] cap = VirtualCommProtocol.encodeCapability(false, false, true, true, 0);
            sendDmtpFrame((byte) 1, (byte) 1, (byte) 3, frame.serial, (short) -996, cap);
            handshakeDone = true;
            Log.i(TAG, "Replied SYSTEM_MSG_HANDSHAKERESP (-996); VirtualComm handshake ready!");
            syncPadConnectSimLoadState();
            notifyPadConnectDeviceCardUpdate();
            publishTileState();
        } else if (frame.msgId == -995) {
            handshakeDone = true;
            Log.i(TAG, "Received SYSTEM_MSG_HANDSHAKEDONE (-995)");
            syncPadConnectSimLoadState();
            publishTileState();
        } else if (frame.msgId == -994) {
            applyPeerCapability(frame.payload);
            byte[] cap = VirtualCommProtocol.encodeCapability(false, false, true, true, 0);
            sendDmtpFrame((byte) 1, (byte) 1, (byte) 3, frame.serial, (short) -993, cap);
            syncPadConnectSimLoadState();
            publishTileState();
        } else if (frame.msgId == -993) {
            applyPeerCapability(frame.payload);
            syncPadConnectSimLoadState();
            publishTileState();
        } else if (frame.msgId == -1001) {
            Log.w(TAG, "Phone notified commcenterd died/restarted: "
                    + CompatSupport.toHex(frame.payload, false, 8));
        }
    }

    private void applyPeerCapability(byte[] payload) {
        VirtualCommProtocol.Capability cap = VirtualCommProtocol.parseCapability(payload);
        if (cap == null) return;
        peerCallShared = cap.callShared;
        peerSmsShared = cap.smsShared;
        peerDataShared = cap.dataShared;
        Log.i(TAG, "Peer VcCapability: call=" + cap.callShared + " sms=" + cap.smsShared
                + " data=" + cap.dataShared + " screenOn=" + cap.screenOn + " forbid=" + cap.forbidFlag);
    }

    private void sendDmtpFrame(byte topicId, byte businessId, byte msgType,
                               short reply, short msgId, byte[] data) {
        short serial = (short) frameSerial.getAndIncrement();
        byte[] encoded = VirtualCommProtocol.encodeDmtpFrame(
                topicId, businessId, msgType, reply, serial, msgId, data);
        boolean ok = sendViaAgent(encoded);
        Log.i(TAG, "TX DmtpFrame msgId=" + msgId + " reply=" + reply
                + " serial=" + serial + " len=" + (data == null ? 0 : data.length) + " ok=" + ok);
    }

    // ==================== Layer 2: DcPackage (0x56) Transport ====================

    private void handleDcPackage(byte[] raw) {
        VirtualCommProtocol.DcPackage pkg = VirtualCommProtocol.parseDcPackage(raw);
        if (pkg == null) return;

        if (pkg.cmd == VirtualCommProtocol.DCP_CMD_DETECT) {
            sendRawDcPackage(VirtualCommProtocol.DCP_CMD_DETECT_ACK,
                    (byte) 0, (short) 0, pkg.serial, (short) 0, (short) 0, null);
            return;
        }
        if (pkg.cmd == VirtualCommProtocol.DCP_CMD_ACTIVE_TRANSPORT) {
            sendRawDcPackage(VirtualCommProtocol.DCP_CMD_ACTIVE_TRANSPORT_ACK,
                    (byte) 0, (short) 0, pkg.serial, (short) 0, (short) 0, null);
            return;
        }
        if (pkg.cmd == VirtualCommProtocol.DCP_CMD_PROBE) {
            sendRawDcPackage(VirtualCommProtocol.DCP_CMD_PROBE_ACK,
                    (byte) 0, (short) 0, pkg.serial, (short) 0, (short) 0, null);
            return;
        }
        if (pkg.cmd == VirtualCommProtocol.DCP_CMD_ACK) {
            return;
        }

        if (pkg.cmd == VirtualCommProtocol.DCP_CMD_PUBLISH
                || pkg.cmd == VirtualCommProtocol.DCP_CMD_RESPONSE) {
            short nextExpect = (short) (pkg.serial + 1);
            if (lastRecvDcpSerial == -1 || (short) (nextExpect - lastRecvDcpSerial) > 0) {
                lastRecvDcpSerial = nextExpect;
            }
            sendViaAgent(VirtualCommProtocol.encodeDcAck(pkg.serial, lastRecvDcpSerial));
        }

        Log.i(TAG, "RX DcPackage cmd=" + pkg.cmd + " topic=" + pkg.topicId + " connId=" + pkg.connId
                + " serial=" + pkg.serial + " msgId=" + pkg.msgId + " add=" + pkg.additional
                + " len=" + pkg.payload.length + " hex=" + CompatSupport.toHex(pkg.payload, false, 48));

        boolean isDatashred = (pkg.topicId == VirtualCommProtocol.TOPIC_DATASHRED);
        if (isDatashred && !datashredIdsLearned) {
            datashredTopicId = pkg.topicId;
            datashredConnId = pkg.connId;
            datashredIdsLearned = true;
            Log.i(TAG, "Learned datashred DMTP route: topicId=" + pkg.topicId + " connId=" + pkg.connId);
        }

        if (isDatashred && pkg.cmd == VirtualCommProtocol.DCP_CMD_PUBLISH) {
            handleDatashredPublish(pkg.topicId, pkg.connId, pkg.msgId, pkg.additional, pkg.payload);
        } else if (isDatashred && pkg.cmd == VirtualCommProtocol.DCP_CMD_RESPONSE) {
            handleDatashredResponse(pkg.msgId, pkg.additional, pkg.payload);
        }
    }

    private void sendDatashredPublish(short msgId, byte[] payload) {
        short serial = (short) dcpSerial.getAndIncrement();
        short add = (short) dmtpAdditional.getAndIncrement();
        sendRawDcPackage(VirtualCommProtocol.DCP_CMD_PUBLISH,
                datashredTopicId, datashredConnId, serial, msgId, add, payload);
        Log.i(TAG, "TX datashred PUBLISH msgId=" + msgId + " serial=" + serial
                + " add=" + add + " len=" + (payload == null ? 0 : payload.length));
    }

    private void sendDatashredResponse(byte topicId, short connId, short msgId,
                                       short reqAdditional, byte[] payload) {
        short serial = (short) dcpSerial.getAndIncrement();
        short rspAdditional = (short) dmtpAdditional.getAndIncrement();
        byte[] safePayload = (payload != null && payload.length > 0) ? payload : new byte[]{0};
        // Verified live on ColorOS: DCP_CMD_RESPONSE carries the request's `additional` token
        // inside the `msgId` header slot, and its own monotonic counter in `additional`.
        sendRawDcPackage(VirtualCommProtocol.DCP_CMD_RESPONSE,
                topicId, connId, serial, reqAdditional, rspAdditional, safePayload);
        Log.i(TAG, "TX datashred RESPONSE reqMsgId=" + msgId + " reqToken=" + reqAdditional
                + " serial=" + serial + " len=" + safePayload.length);
    }

    private void sendRawDcPackage(byte cmd, byte topicId, short connId, short serial,
                                  short msgId, short additional, byte[] data) {
        sendViaAgent(VirtualCommProtocol.encodeDcPackage(
                cmd, topicId, connId, serial, msgId, additional, data));
    }

    // ==================== Layer 3: VirtualData ("datashred") Control Plane ====================

    private void handleDatashredPublish(byte topicId, short connId, short msgId,
                                        short reqAdditional, byte[] data) {
        switch (msgId) {
            case 56: {
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, new byte[0]);
                if (!dataCtrlReady) {
                    dataCtrlReady = true;
                    Log.i(TAG, "Master VirtualData ctrlChannelEnable received; replying with slave init");
                    sendDatashredPublish((short) 56, new byte[0]);
                    sendDatashredPublish((short) 1, new byte[]{15});
                    sendRemoteConfigStatusUpdate();
                    if (shareNetEnabled) {
                        p2pChannelRequested = false;
                        activeP2pGw = null;
                        sendShareConfirmAndRequestChannel(2);
                        scheduleDataStart(600L, false);
                        startHighSpeedP2pFlow();
                    }
                }
                break;
            }
            case 1: {
                if (data.length > 0) remoteDataVer = data[0];
                Log.i(TAG, "Master VirtualData verCode=" + remoteDataVer);
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, new byte[]{15});
                break;
            }
            case 52: {
                Log.i(TAG, "Master RemoteConfigStatus: " + MiniProtobuf.formatRemoteConfigStatus(data));
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, buildSlaveConfigStatus());
                break;
            }
            case 53: {
                remoteP2pMac = new String(data, StandardCharsets.UTF_8);
                Log.i(TAG, "Master P2P MAC=" + remoteP2pMac);
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, new byte[0]);
                break;
            }
            case 54: {
                String localMac = activeLocalP2pMac != null ? activeLocalP2pMac : getLocalP2pMac();
                Log.i(TAG, "Master requested slave P2P MAC -> replying " + localMac);
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, new byte[0]);
                sendDatashredPublish((short) 53, localMac.getBytes(StandardCharsets.UTF_8));
                break;
            }
            case 55: {
                int chlType = (int) MiniProtobuf.readVarintField(data, 1, 1);
                String mac = MiniProtobuf.readStringField(data, 2);
                Log.i(TAG, "Master RemoteDataChlMacAddrUpdate chlType=" + chlType + " mac=" + mac);
                String replyMac = (chlType == 2)
                        ? getLocalBtMac()
                        : (activeLocalP2pMac != null ? activeLocalP2pMac : getLocalP2pMac());
                sendDatashredResponse(topicId, connId, msgId, reqAdditional,
                        MiniProtobuf.encodeRemoteDataChlMacAddr(chlType, replyMac));
                break;
            }
            case 101: {
                int slotId = (int) MiniProtobuf.readVarintField(data, 1, 0);
                Log.i(TAG, "MasterShareConfirmReq slotId=" + slotId + " -> allow=true");
                sendDatashredResponse(topicId, connId, msgId, reqAdditional,
                        MiniProtobuf.encodeShareConfirmRsp(true));
                sendDatashredPublish((short) 204,
                        MiniProtobuf.encodeSlaveShareConfirmUpdate(slotId, true));
                break;
            }
            case 102: {
                MiniProtobuf.MasterNetworkInfo info = MiniProtobuf.parseMasterNetworkInfo(data);
                applyMasterNetworkInfo(info);
                sendDatashredResponse(topicId, connId, msgId, reqAdditional,
                        MiniProtobuf.encodeNetworkInfoResp(info.slotId, 0));
                if (shareNetEnabled) {
                    sendShareDataChange(true, "connected");
                    String chlAddr = info.dataChannelAddr;
                    if (CompatSupport.isValidP2pGateway(chlAddr) && SystemClock.elapsedRealtime() >= bridgeRetryAfter) {
                        String iface = activeP2pIface != null
                                ? activeP2pIface : CompatSupport.findActiveP2pIface(true);
                        if (iface != null) {
                            activeP2pGw = chlAddr;
                            activeP2pIface = iface;
                            p2pNegotiationAttempts = 0;
                            worker.removeCallbacks(p2pMonitorTask);
                            Log.i(TAG, "Master switched to HIGH-SPEED Wi-Fi P2P channel! gw="
                                    + chlAddr + " iface=" + iface);
                            dispatchP2pGateway(chlAddr, iface);
                        }
                    } else if ("192.168.199.2".equals(chlAddr) && activeP2pGw != null) {
                        activeP2pGw = null;
                        dispatchP2pGateway("", "");
                    }
                }
                break;
            }
            case 105: {
                int slotId = (int) MiniProtobuf.readVarintField(data, 1, 0);
                int subId = (int) MiniProtobuf.readVarintField(data, 2, 0);
                defaultDataSlotId = slotId;
                Log.i(TAG, "Master DefaultDataSubIdUpdate slotId=" + slotId + " subId=" + subId);
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, new byte[0]);
                break;
            }
            case 51:
            case 103:
            case 104:
            case 106:
            case 107:
            case 108:
            case 109: {
                Log.i(TAG, "Master VirtualData notify msgId=" + msgId
                        + " hex=" + CompatSupport.toHex(data, false, 32));
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, new byte[0]);
                break;
            }
            default: {
                Log.i(TAG, "Unhandled datashred msgId=" + msgId + " len=" + data.length);
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, new byte[0]);
                break;
            }
        }
    }

    private void handleDatashredResponse(short msgId, short additional, byte[] data) {
        if (msgId == 52 && data.length > 0) {
            Log.i(TAG, "MasterRsp RemoteConfigStatus: " + MiniProtobuf.formatRemoteConfigStatus(data));
        } else if (msgId == 1 && data.length > 0) {
            remoteDataVer = data[0];
            Log.i(TAG, "Master verCode rsp=" + remoteDataVer);
        } else {
            Log.i(TAG, "datashred RESPONSE msgId=" + msgId + " add=" + additional
                    + " hex=" + CompatSupport.toHex(data, false, 32));
        }
    }

    private void applyMasterNetworkInfo(MiniProtobuf.MasterNetworkInfo info) {
        masterDataChannelAddr = info.dataChannelAddr;
        masterDataChannelAddrV6 = info.dataChannelAddrV6;
        masterCellularMtu = info.cellMtu;
        masterDataChannelMtu = info.dataChannelMtu;
        masterDnses = info.dnses;
        Log.i(TAG, "MasterSlaveNetworkInfoUpdate: slot=" + info.slotId + " cid=" + info.cid
                + " proto=" + info.protoType + " cellMtu=" + info.cellMtu + " chlMtu=" + info.dataChannelMtu
                + " dataChlAddr=" + info.dataChannelAddr + " dataChlAddrV6=" + info.dataChannelAddrV6
                + " cellAddrs=" + info.cellAddrs + " dns=" + info.dnses + " gw=" + info.gateways);
    }

    private void sendRemoteConfigStatusUpdate() {
        sendDatashredPublish((short) 52, buildSlaveConfigStatus());
    }

    private void sendShareConfirmAndRequestChannel(int channelType) {
        sendDatashredPublish((short) 204, MiniProtobuf.encodeSlaveShareConfirmUpdate(defaultDataSlotId, true));
        sendDatashredPublish((short) 205, new byte[0]);
        sendDataChannelControl(channelType, true, false);
        String mac = (channelType == 2) ? getLocalBtMac() : getLocalP2pMac();
        sendDatashredPublish((short) 55, MiniProtobuf.encodeRemoteDataChlMacAddr(channelType, mac));
    }

    private void sendDataChannelControl(int channelType, boolean requireChl, boolean force) {
        sendDatashredPublish((short) 210,
                MiniProtobuf.encodeSlaveMasterDataChannelMsg(requireChl, channelType, force));
    }

    private void sendShareDataChange(boolean connected, String reason) {
        sendDatashredPublish((short) 203, MiniProtobuf.encodeShareDataChange(connected, reason));
    }

    private byte[] buildSlaveConfigStatus() {
        return MiniProtobuf.encodeSlaveConfigStatus(isWifiEnabled(), false, shareNetEnabled);
    }

    private static String getLocalP2pMac() {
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

    private static String getLocalBtMac() {
        return "02:00:00:00:00:00";
    }
}

package local.tabs9.opluscompat;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Orchestrates the ColorOS VirtualComm (OAF app:virtualcomm:1.0) and VirtualData ("datashred")
 * control plane inside com.oplus.padconnect so Tab S9 can interoperate with an unmodified
 * OnePlus/OPPO phone for Communication Sharing (5G Network Sharing).
 *
 * UI/DataBus/QS-Tile synchronization is delegated to {@link PadConnectVcommSync} and
 * Wi-Fi P2P / network / screen-off power-saving coordination to {@link P2pChannelCoordinator}.
 */
final class VirtualCommBridge implements PadConnectVcommSync.Host, P2pChannelCoordinator.Host {
    private static final String TAG = "TabS9VComm";
    private static final String PREFS = "tabs9_vcomm_state";

    private static final long[] RECONNECT_BACKOFF_MS = {3000L, 8000L, 20000L, 45000L, 60000L};

    private static final VirtualCommBridge INSTANCE = new VirtualCommBridge();

    private final HandlerThread workerThread;
    private final Handler worker;
    private final PadConnectVcommSync uiSync;
    private final P2pChannelCoordinator p2pCoord;
    private final AtomicInteger frameSerial = new AtomicInteger(1);
    private final AtomicInteger dcpSerial = new AtomicInteger(0);
    private final AtomicInteger dmtpAdditional = new AtomicInteger(1);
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
    private volatile String remoteP2pMac;
    private volatile String peerBtAddress;

    // Last received MasterSlaveNetworkInfoUpdate values
    private volatile String masterDataChannelAddr;
    private volatile String masterDataChannelAddrV6;
    private volatile int masterCellularMtu;
    private volatile int masterDataChannelMtu;
    private volatile List<String> masterDnses = Collections.emptyList();

    private short lastRecvDcpSerial = -1;
    private int reconnectAttempt = 0;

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
        uiSync = new PadConnectVcommSync(this, worker);
        p2pCoord = new P2pChannelCoordinator(this, worker);
    }

    static VirtualCommBridge getInstance() {
        return INSTANCE;
    }

    void installInPadConnect(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        this.appClassLoader = loader;
        VirtualCommOafXml.installInPadConnect(module, loader);
        uiSync.hookPadConnectVirtualCommApis(module, loader);
        uiSync.hookSettingsGlobalForVcomm(module);
        hookPadConnectStartup(module, loader);
        Log.i(TAG, "Installed VirtualComm + VirtualData bridge in com.oplus.padconnect");
    }

    // ==================== Host Implementations ====================

    @Override
    public Context getAppContext() {
        return appContext;
    }

    @Override
    public ClassLoader getAppClassLoader() {
        return appClassLoader;
    }

    @Override
    public String getPeerBtAddress() {
        return peerBtAddress;
    }

    @Override
    public boolean isOafConnected() {
        return oafConnected;
    }

    @Override
    public boolean isDataCtrlReady() {
        return dataCtrlReady;
    }

    @Override
    public boolean isReadyForSharing() {
        return oafConnected && handshakeDone && peerDataShared;
    }

    @Override
    public boolean isShareNetEnabled() {
        return shareNetEnabled;
    }

    @Override
    public void refreshScreenState() {
        worker.post(() -> p2pCoord.refreshScreenState(appContext));
    }

    @Override
    public boolean isP2pActive() {
        return p2pCoord.isP2pActive();
    }

    @Override
    public void publishTileState() {
        uiSync.publishTileState();
    }

    @Override
    public void triggerConnectSoon(long delayMs) {
        scheduleBoundedReconnect(delayMs);
    }

    // ==================== PadConnect Lifecycle & Agent Binding ====================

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
            Field ctxField = HookLookup.findField(appClass, "f", Context.class, true);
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
                        p2pCoord.onPadConnectP2pStateChanged(p2pUp);
                        return res;
                    });
                }
            }
        } catch (ReflectiveOperationException ignored) {}
    }

    private void initContext(Context ctx) {
        if (ctx == null) return;
        appContext = ctx.getApplicationContext();
        shareNetEnabled = false;
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(PadConnectVcommSync.KEY_SHARE_NET_SHORTCUT, 0).apply();
        p2pCoord.initContext(appContext);
        uiSync.ensureTileCommandReceiver(appContext);
        stopDataService();
        uiSync.publishTileState();
        scheduleBoundedReconnect(3000L);
        Log.i(TAG, "VirtualCommBridge initialized, shareNetEnabled=" + shareNetEnabled);
    }

    private void scheduleBoundedReconnect(long initialDelayMs) {
        worker.post(() -> {
            if (oafConnected) return;
            reconnectAttempt = 0;
            worker.removeCallbacks(reconnectPollTask);
            worker.postDelayed(reconnectPollTask, initialDelayMs);
        });
    }

    @Override
    public void onUserToggleShareNetwork(boolean enabled, boolean fromForegroundUi) {
        Log.i(TAG, "User toggled Use Phone Network -> " + enabled + " (fgUi=" + fromForegroundUi + ")");
        shareNetEnabled = enabled;
        Context ctx = appContext;
        if (ctx != null) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(PadConnectVcommSync.KEY_SHARE_NET_SHORTCUT, enabled ? 1 : 0).apply();
        }
        uiSync.publishTileState();
        uiSync.syncUseNetStatus(enabled);
        worker.post(() -> {
            if (shareNetEnabled != enabled) return;
            p2pCoord.resetRetryBackoff();
            if (!oafConnected) {
                if (enabled) triggerConnectSoon(100L);
                else stopDataService();
                uiSync.publishTileState();
                return;
            }
            if (dataCtrlReady) {
                sendRemoteConfigStatusUpdate();
                if (enabled) {
                    sendShareConfirmAndRequestChannel(2);
                    scheduleDataStart(250L, fromForegroundUi);
                    p2pCoord.onSharingStarted();
                } else {
                    boolean hadP2p = p2pCoord.stopAndReleaseForUserOff();
                    stopDataService();
                    if (hadP2p) {
                        sendDataChannelControl(1, false, true);
                    }
                    sendDataChannelControl(2, false, true);
                    sendDatashredPublish((short) 206, new byte[0]);
                    sendShareDataChange(false, "user_off");
                    p2pCoord.releaseHighSpeedP2pIfOwned();
                }
            } else if (!enabled) {
                p2pCoord.stopAndReleaseForUserOff();
                stopDataService();
                p2pCoord.releaseHighSpeedP2pIfOwned();
            }
            uiSync.publishTileState();
        });
    }

    // ==================== VirtualDataEthService Lifecycle ====================

    void onCastIdle() {
        p2pCoord.onCastIdle();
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
            p2pCoord.redispatchActiveGatewayIfMatches(peerBtAddress);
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

    // ==================== OAF Connection Callbacks ====================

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
                if (transportType == 1) {
                    p2pCoord.onSecondaryP2pTransportConnected();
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
            uiSync.publishTileState();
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
            masterDataChannelAddr = null;
            masterDataChannelAddrV6 = null;
            masterDnses = Collections.emptyList();
            masterCellularMtu = masterDataChannelMtu = 0;
            worker.removeCallbacks(verifyFallbackTask);
            p2pCoord.resetOnDisconnect();
            CompatPrefs.setPeerAppRelayEnabled(appContext, true);
            stopDataService();
            uiSync.syncSimLoadState();
            uiSync.notifyDeviceCardUpdate();
            uiSync.publishTileState();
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
            byte[] cap = VirtualCommProtocol.encodeCapability(false, false, true, p2pCoord.isScreenOn(), 0);
            sendDmtpFrame((byte) 1, (byte) 1, (byte) 3, frame.serial, (short) -996, cap);
            handshakeDone = true;
            Log.i(TAG, "Replied SYSTEM_MSG_HANDSHAKERESP (-996); VirtualComm handshake ready!");
            uiSync.syncSimLoadState();
            uiSync.notifyDeviceCardUpdate();
            uiSync.publishTileState();
        } else if (frame.msgId == -995) {
            handshakeDone = true;
            Log.i(TAG, "Received SYSTEM_MSG_HANDSHAKEDONE (-995)");
            uiSync.syncSimLoadState();
            uiSync.publishTileState();
        } else if (frame.msgId == -994) {
            applyPeerCapability(frame.payload);
            if (shareNetEnabled) p2pCoord.refreshScreenState(appContext);
            byte[] cap = VirtualCommProtocol.encodeCapability(false, false, true, p2pCoord.isScreenOn(), 0);
            sendDmtpFrame((byte) 1, (byte) 1, (byte) 3, frame.serial, (short) -993, cap);
            uiSync.syncSimLoadState();
            uiSync.publishTileState();
        } else if (frame.msgId == -993) {
            applyPeerCapability(frame.payload);
            if (shareNetEnabled) p2pCoord.refreshScreenState(appContext);
            uiSync.syncSimLoadState();
            uiSync.publishTileState();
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

    @Override
    public void sendDatashredPublish(short msgId, byte[] payload) {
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
                        sendShareConfirmAndRequestChannel(2);
                        scheduleDataStart(600L, false);
                        p2pCoord.onSharingStarted();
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
                MiniProtobuf.RemoteConfigStatus status = MiniProtobuf.parseRemoteConfigStatus(data);
                Log.i(TAG, "Master RemoteConfigStatus: " + status);
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, buildSlaveConfigStatus());
                p2pCoord.onMasterConfigStatus(status.isP2pAvailable());
                break;
            }
            case 53: {
                remoteP2pMac = new String(data, StandardCharsets.UTF_8);
                Log.i(TAG, "Master P2P MAC=" + remoteP2pMac);
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, new byte[0]);
                break;
            }
            case 54: {
                String localMac = p2pCoord.getPreferredLocalP2pMac();
                Log.i(TAG, "Master requested slave P2P MAC -> replying " + localMac);
                sendDatashredResponse(topicId, connId, msgId, reqAdditional, new byte[0]);
                sendDatashredPublish((short) 53, localMac.getBytes(StandardCharsets.UTF_8));
                break;
            }
            case 55: {
                int chlType = (int) MiniProtobuf.readVarintField(data, 1, 1);
                String mac = MiniProtobuf.readStringField(data, 2);
                Log.i(TAG, "Master RemoteDataChlMacAddrUpdate chlType=" + chlType + " mac=" + mac);
                String replyMac = (chlType == 2) ? getLocalBtMac() : p2pCoord.getPreferredLocalP2pMac();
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
                    p2pCoord.applyMasterP2pGateway(info.dataChannelAddr, info.dataChannelAddrV6);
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
            MiniProtobuf.RemoteConfigStatus status = MiniProtobuf.parseRemoteConfigStatus(data);
            Log.i(TAG, "MasterRsp RemoteConfigStatus: " + status);
            p2pCoord.onMasterConfigStatus(status.isP2pAvailable());
        } else if (msgId == 1 && data.length > 0) {
            remoteDataVer = data[0];
            Log.i(TAG, "Master verCode rsp=" + remoteDataVer);
        } else {
            Log.i(TAG, "datashred RESPONSE msgId=" + msgId + " add=" + additional
                    + " hex=" + CompatSupport.toHex(data, false, 32));
        }
    }

    private void applyMasterNetworkInfo(MiniProtobuf.MasterNetworkInfo info) {
        boolean changed = masterCellularMtu != info.cellMtu || masterDataChannelMtu != info.dataChannelMtu
                || !masterDnses.equals(info.dnses);
        masterDataChannelAddr = info.dataChannelAddr;
        masterDataChannelAddrV6 = info.dataChannelAddrV6;
        masterCellularMtu = info.cellMtu;
        masterDataChannelMtu = info.dataChannelMtu;
        masterDnses = info.dnses;
        synchronized (ethBindLock) {
            if (changed && ethBinding != null && shareNetEnabled) scheduleDataStart(0L, false);
        }
        Log.i(TAG, "MasterSlaveNetworkInfoUpdate: slot=" + info.slotId + " cid=" + info.cid
                + " proto=" + info.protoType + " cellMtu=" + info.cellMtu + " chlMtu=" + info.dataChannelMtu
                + " dataChlAddr=" + info.dataChannelAddr + " dataChlAddrV6=" + info.dataChannelAddrV6
                + " cellAddrs=" + info.cellAddrs + " dns=" + info.dnses + " gw=" + info.gateways);
    }

    @Override
    public void sendRemoteConfigStatusUpdate() {
        sendDatashredPublish((short) 52, buildSlaveConfigStatus());
    }

    @Override
    public void sendShareConfirmAndRequestChannel(int channelType) {
        sendDatashredPublish((short) 204, MiniProtobuf.encodeSlaveShareConfirmUpdate(defaultDataSlotId, true));
        sendDatashredPublish((short) 205, new byte[0]);
        sendDataChannelControl(channelType, true, false);
        String mac = (channelType == 2) ? getLocalBtMac() : P2pChannelCoordinator.getLocalP2pMac();
        sendDatashredPublish((short) 55, MiniProtobuf.encodeRemoteDataChlMacAddr(channelType, mac));
    }

    @Override
    public void sendDataChannelControl(int channelType, boolean requireChl, boolean force) {
        sendDatashredPublish((short) 210,
                MiniProtobuf.encodeSlaveMasterDataChannelMsg(requireChl, channelType, force));
    }

    private void sendShareDataChange(boolean connected, String reason) {
        sendDatashredPublish((short) 203, MiniProtobuf.encodeShareDataChange(connected, reason));
    }

    private byte[] buildSlaveConfigStatus() {
        return MiniProtobuf.encodeSlaveConfigStatus(p2pCoord.isWifiEnabled(), false, shareNetEnabled, p2pCoord.isScreenOn());
    }

    private static String getLocalBtMac() {
        return "02:00:00:00:00:00";
    }
}

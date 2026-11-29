package local.tabs9.opluscompat;

import android.content.Context;
import android.util.Log;
import com.heytap.accessory.BaseJobAgent;
import com.heytap.accessory.BaseSocket;
import com.heytap.accessory.bean.PeerAccessory;
import com.heytap.accessory.bean.PeerAgent;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * OAF consumer agent loaded by com.oplus.padconnect's ClassLoader (which owns
 * com.heytap.accessory.BaseJobAgent). Communicates back to VirtualCommBridge in the
 * LSPosed module ClassLoader exclusively through boot-ClassLoader java.util.function
 * callbacks to avoid cross-ClassLoader class duplication.
 */
public final class VirtualCommAgent extends BaseJobAgent {
    private static final String TAG = "TabS9VComm";
    private static final String AUTH_CONTAINER = "com.oplus.subsys";
    private static final int DEFAULT_CHANNEL_ID = 8001;

    private static volatile VirtualCommAgent sInstance;
    private static volatile Consumer<Object[]> sOnConnected;
    private static volatile IntConsumer sOnDisconnected;
    private static volatile Consumer<byte[]> sOnFrame;

    private final Map<Long, ServiceConnection> connections = new ConcurrentHashMap<>();
    private volatile ServiceConnection activeSocket;
    private volatile int activeChannelId = DEFAULT_CHANNEL_ID;
    private volatile String activePeerAddress;

    public VirtualCommAgent(Context context) {
        super("VirtualCommAgent", context, ServiceConnection.class);
        sInstance = this;
        Log.i(TAG, "VirtualCommAgent constructed, channelId=" + getServiceChannelId(0));
    }

    public static void setCallbacks(Consumer<Object[]> onConnected,
                                    IntConsumer onDisconnected,
                                    Consumer<byte[]> onFrame) {
        sOnConnected = onConnected;
        sOnDisconnected = onDisconnected;
        sOnFrame = onFrame;
    }

    public static void ensureStarted(Context context) {
        VirtualCommAgent inst = sInstance;
        if (inst != null) {
            inst.triggerFindPeer();
            return;
        }
        if (context == null) return;
        Log.i(TAG, "Requesting VirtualCommAgent from BaseJobAgent");
        BaseJobAgent.requestAgent(
                context.getApplicationContext(),
                VirtualCommAgent.class.getName(),
                new BaseJobAgent.RequestAgentCallback() {
                    @Override
                    public void onAgentAvailable(BaseJobAgent agent) {
                        Log.i(TAG, "VirtualCommAgent available: " + agent);
                        if (agent instanceof VirtualCommAgent) {
                            sInstance = (VirtualCommAgent) agent;
                            ((VirtualCommAgent) agent).triggerFindPeer();
                        }
                    }

                    @Override
                    public void onError(int errorCode, String message) {
                        Log.w(TAG, "VirtualCommAgent requestAgent failed: " + errorCode + " " + message);
                    }
                });
    }

    public static boolean sendStatic(byte[] data) {
        VirtualCommAgent inst = sInstance;
        return inst != null && inst.sendBytes(data);
    }

    public void triggerFindPeer() {
        if (isConnected()) return;
        Log.i(TAG, "Triggering findPeerAgents for app:virtualcomm:1.0");
        findPeerAgents();
    }

    public boolean isConnected() {
        ServiceConnection sock = activeSocket;
        return sock != null && sock.isConnected();
    }

    public boolean sendBytes(byte[] data) {
        ServiceConnection sock = activeSocket;
        if (sock == null || !sock.isConnected() || data == null || data.length == 0) {
            return false;
        }
        int ch = activeChannelId > 0 ? activeChannelId : DEFAULT_CHANNEL_ID;
        try {
            sock.send(ch, data);
            return true;
        } catch (IOException error) {
            Log.w(TAG, "Failed to send " + data.length + " bytes on ch " + ch, error);
            return false;
        }
    }

    @Override
    public void onFindPeerAgentsResponse(PeerAgent[] peerAgents, int result) {
        Log.i(TAG, "onFindPeerAgentsResponse result=" + result
                + " count=" + (peerAgents == null ? 0 : peerAgents.length));
        if (result != 0 || peerAgents == null) return;
        for (PeerAgent peer : peerAgents) {
            if (peer == null) continue;
            PeerAccessory acc = peer.getAccessory();
            long accId = acc != null ? acc.getId() : 0L;
            int transport = acc != null ? acc.getTransportType() : -1;
            String addr = acc != null ? acc.getAddress() : "";
            Log.i(TAG, "Found peer app=" + peer.getAppName()
                    + " agentId=" + peer.getAgentId()
                    + " accId=" + accId + " transport=" + transport + " addr=" + addr);
            if (!AUTH_CONTAINER.equals(peer.getAppName())) continue;
            if (connections.containsKey(accId)) continue;
            Log.i(TAG, "Requesting service connection to " + peer.getAppName()
                    + " transport=" + transport);
            requestServiceConnection(peer);
        }
    }

    @Override
    public void onPeerAgentsUpdated(PeerAgent[] peerAgents, int result) {
        Log.i(TAG, "onPeerAgentsUpdated result=" + result
                + " count=" + (peerAgents == null ? 0 : peerAgents.length));
        if (result == 1 && peerAgents != null) {
            onFindPeerAgentsResponse(peerAgents, 0);
        }
    }

    @Override
    public void onServiceConnectionRequested(PeerAgent peerAgent) {
        if (peerAgent != null) {
            Log.i(TAG, "Accepting incoming VirtualComm connection from " + peerAgent.getAppName());
            acceptServiceConnectionRequest(peerAgent);
        }
    }

    @Override
    public void onServiceConnectionResponse(PeerAgent peerAgent, BaseSocket socket, int result) {
        PeerAccessory acc = peerAgent != null ? peerAgent.getAccessory() : null;
        long accId = acc != null ? acc.getId() : 0L;
        int transport = acc != null ? acc.getTransportType() : -1;
        Log.i(TAG, "onServiceConnectionResponse result=" + result
                + " accId=" + accId + " transport=" + transport
                + " socket=" + (socket != null));
        if (result != 0 || !(socket instanceof ServiceConnection)) return;

        ServiceConnection conn = (ServiceConnection) socket;
        conn.accessoryId = accId;
        conn.transportType = transport;
        conn.peerAddress = acc != null ? acc.getAddress() : null;
        connections.put(accId, conn);

        int ch = getServiceChannelId(0);
        if (ch <= 0) ch = conn.getServiceChannelId(0);
        if (ch <= 0) ch = DEFAULT_CHANNEL_ID;

        if (activeSocket == null || !activeSocket.isConnected()) {
            activeSocket = conn;
            activeChannelId = ch;
            if (conn.peerAddress != null && !conn.peerAddress.isEmpty()) {
                activePeerAddress = conn.peerAddress;
            }
        }
        Consumer<Object[]> cb = sOnConnected;
        if (cb != null) {
            cb.accept(new Object[]{Long.valueOf(accId), Integer.valueOf(transport), conn.peerAddress});
        }
    }

    @Override
    public void onError(PeerAgent peerAgent, String message, int errorCode) {
        Log.w(TAG, "onError code=" + errorCode + " msg=" + message);
    }

    public final class ServiceConnection extends BaseSocket {
        long accessoryId;
        int transportType;
        String peerAddress;

        public ServiceConnection() {
            super(ServiceConnection.class.getName());
        }

        @Override
        public void onReceive(long connectionId, int channelId, byte[] data) {
            if (data == null || data.length == 0) return;
            Consumer<byte[]> cb = sOnFrame;
            if (cb != null) {
                cb.accept(data);
            }
        }

        @Override
        public void onError(int channelId, String errorMessage, int errorCode) {
            Log.w(TAG, "Socket onError ch=" + channelId + " code=" + errorCode + " msg=" + errorMessage);
        }

        @Override
        public void onServiceConnectionLost(long connectionId, int errorCode) {
            Log.i(TAG, "Socket lost connId=" + connectionId + " accId=" + accessoryId + " code=" + errorCode);
            connections.remove(accessoryId);
            if (activeSocket == this) {
                activeSocket = connections.isEmpty() ? null : connections.values().iterator().next();
            }
            if (activeSocket == null) {
                IntConsumer cb = sOnDisconnected;
                if (cb != null) {
                    cb.accept(errorCode);
                }
            }
        }
    }
}

package com.heytap.accessory;

import android.content.Context;
import com.heytap.accessory.bean.PeerAgent;

public abstract class BaseJobAgent {
    public interface RequestAgentCallback {
        void onAgentAvailable(BaseJobAgent agent);
        void onError(int errorCode, String message);
    }

    public BaseJobAgent(String name, Context context, Class<? extends BaseSocket> socketClass) {}

    public static void requestAgent(Context context, String className, RequestAgentCallback callback) {}

    public final synchronized void findPeerAgents() {}
    public final void requestServiceConnection(PeerAgent peerAgent) {}
    public void acceptServiceConnectionRequest(PeerAgent peerAgent) {}
    public int getServiceChannelId(int index) { return -1; }
    public Context getApplicationContext() { return null; }

    public void onError(PeerAgent peerAgent, String message, int errorCode) {}
    public void onFindPeerAgentsResponse(PeerAgent[] peerAgents, int result) {}
    public void onPeerAgentsUpdated(PeerAgent[] peerAgents, int result) {}
    public void onServiceConnectionRequested(PeerAgent peerAgent) {}
    public void onServiceConnectionResponse(PeerAgent peerAgent, BaseSocket socket, int result) {}
}

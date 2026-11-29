package com.heytap.accessory;

import com.heytap.accessory.bean.PeerAgent;
import java.io.IOException;

public abstract class BaseSocket {
    public BaseSocket(String name) {}

    public boolean isConnected() { return false; }
    public void close() {}
    public PeerAgent getConnectedPeerAgent() { return null; }
    public String getConnectionId() { return null; }
    public int getServiceChannelId(int index) { return -1; }
    public void send(int channelId, byte[] data) throws IOException {}

    public abstract void onError(int channelId, String errorMessage, int errorCode);
    public abstract void onReceive(long connectionId, int channelId, byte[] data);
    public abstract void onServiceConnectionLost(long connectionId, int errorCode);
}

package com.oplus.wrapper.bluetooth;

import android.util.Log;
import java.lang.reflect.Field;

public final class BluetoothServerSocket {
    private final android.bluetooth.BluetoothServerSocket socket;

    public BluetoothServerSocket(android.bluetooth.BluetoothServerSocket socket) {
        this.socket = socket;
    }

    public static int getChannel(android.bluetooth.BluetoothServerSocket socket) {
        // One UI leaves the server's channel at -1 for SDP-based RFCOMM listeners.
        // Its BluetoothSocket receives the dynamic port when the server binds.
        int channel = socket.getPsm();
        if (channel <= 0) {
            try {
                Field listenerField = android.bluetooth.BluetoothServerSocket.class.getDeclaredField("mSocket");
                listenerField.setAccessible(true);
                android.bluetooth.BluetoothSocket listener =
                        (android.bluetooth.BluetoothSocket) listenerField.get(socket);
                Field port = android.bluetooth.BluetoothSocket.class.getDeclaredField("mPort");
                port.setAccessible(true);
                channel = port.getInt(listener);
            } catch (ReflectiveOperationException | RuntimeException error) {
                Log.w("TabS9Oplus", "Unable to read assigned Bluetooth port", error);
            }
        }
        Log.i("TabS9Oplus", "Framework assigned Bluetooth channel " + channel);
        return channel;
    }

    public int getChannel() {
        return getChannel(socket);
    }
}

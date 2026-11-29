package local.tabs9.opluscompat;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.content.Context;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Adapts ColorOS-only OplusBluetoothAdapter / OplusBluetoothDevice extensions inside
 * com.heytap.accessory to standard Android 15 Bluetooth APIs on Samsung One UI 7.
 */
final class BluetoothCompat {
    private static final String TAG = CompatSupport.TAG;
    private static final UUID INSECURE_AFP_UUID =
            UUID.fromString("a49ecc15-cb06-495c-9f4f-bb80a90cdf00");

    void install(LinkerCompat module, ClassLoader loader, SecurePairLink securePairLink)
            throws ReflectiveOperationException {
        adaptRfcommListener(module, loader);
        Class<?> ext = Class.forName("android.bluetooth.OplusBluetoothDevice", false, loader);
        Field deviceField = findDeviceField(ext);
        if (deviceField != null) {
            adaptGattConnect(module, ext, deviceField);
            adaptFastRfcomm(module, ext, deviceField, securePairLink);
        }
    }

    private static Field findDeviceField(Class<?> ext) {
        for (Field f : ext.getDeclaredFields()) {
            if (f.getType() == BluetoothDevice.class) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static void adaptRfcommListener(LinkerCompat module, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> extension = Class.forName("android.bluetooth.OplusBluetoothAdapter", false, loader);
        Method listen = extension.getDeclaredMethod(
                "listenUsingInsecureRfcommWithServiceRecord", String.class, UUID.class);
        // The donor opens a socket before trying to access a ColorOS-only member.
        // Use the same Android listener directly so the socket is retained on One UI.
        module.hook(listen).intercept(chain -> BluetoothAdapter.getDefaultAdapter()
                .listenUsingInsecureRfcommWithServiceRecord(
                        (String) chain.getArg(0), (UUID) chain.getArg(1)));
    }

    private static void adaptGattConnect(LinkerCompat module, Class<?> ext, Field targetField) {
        int hooked = 0;
        for (Method m : ext.getDeclaredMethods()) {
            if (!"connectGatt".equals(m.getName()) || m.getReturnType() != BluetoothGatt.class) continue;
            Class<?>[] params = m.getParameterTypes();
            if (params.length < 3 || params[0] != Context.class
                    || params[1] != boolean.class || params[2] != BluetoothGattCallback.class) continue;
            module.hook(m).intercept(chain -> {
                BluetoothDevice dev = (BluetoothDevice) targetField.get(chain.getThisObject());
                if (dev == null) return null;
                Context ctx = (Context) chain.getArg(0);
                boolean autoConnect = Boolean.TRUE.equals(chain.getArg(1));
                BluetoothGattCallback cb = (BluetoothGattCallback) chain.getArg(2);
                int transport = (params.length >= 4 && params[3] == int.class)
                        ? ((Integer) chain.getArg(3)).intValue() : BluetoothDevice.TRANSPORT_LE;
                if (transport != BluetoothDevice.TRANSPORT_AUTO
                        && transport != BluetoothDevice.TRANSPORT_BREDR
                        && transport != BluetoothDevice.TRANSPORT_LE) {
                    transport = BluetoothDevice.TRANSPORT_LE;
                }
                return dev.connectGatt(ctx, autoConnect, cb, transport);
            });
            hooked++;
        }
        module.log(Log.INFO, TAG,
                "Adapted " + hooked + " OplusBluetoothDevice.connectGatt method(s) to standard Android GATT");
    }

    private static void adaptFastRfcomm(LinkerCompat module, Class<?> ext, Field targetField,
                                        SecurePairLink securePairLink) {
        Method directPortMethod = null;
        try {
            directPortMethod = BluetoothDevice.class.getDeclaredMethod("createInsecureRfcommSocket", int.class);
            directPortMethod.setAccessible(true);
        } catch (Throwable t) {
            module.log(Log.INFO, TAG,
                    "BluetoothDevice.createInsecureRfcommSocket(int) unavailable: " + t.getMessage());
        }
        final Method hiddenDirectPort = directPortMethod;
        int hooked = 0;
        for (Method m : ext.getDeclaredMethods()) {
            String name = m.getName();
            Class<?>[] params = m.getParameterTypes();
            if ("createEnhanceInsecureRfcommSocket".equals(name)
                    && params.length >= 1 && params[0] == int.class) {
                module.hook(m).intercept(chain -> {
                    BluetoothDevice dev = (BluetoothDevice) targetField.get(chain.getThisObject());
                    if (dev == null) return null;
                    if (securePairLink != null) securePairLink.cancelForPeer(dev.getAddress());
                    int port = ((Integer) chain.getArg(0)).intValue();
                    if (hiddenDirectPort != null && port > 0) {
                        try {
                            Object sock = hiddenDirectPort.invoke(dev, port);
                            if (sock != null) {
                                module.log(Log.INFO, TAG,
                                        "Adapted outbound fast RFCOMM(port=" + port + ") via direct channel");
                                return sock;
                            }
                        } catch (Throwable t) {
                            module.log(Log.INFO, TAG,
                                    "Direct RFCOMM port " + port + " unavailable, falling back to UUID: " + t);
                        }
                    }
                    module.log(Log.INFO, TAG,
                            "Adapted outbound fast RFCOMM(port=" + port + ") via standard insecure UUID");
                    return dev.createInsecureRfcommSocketToServiceRecord(INSECURE_AFP_UUID);
                });
                hooked++;
            } else if ("createEnhanceInsecureRfcommSocketToServiceRecord".equals(name)
                    && params.length >= 1 && params[0] == UUID.class) {
                module.hook(m).intercept(chain -> {
                    BluetoothDevice dev = (BluetoothDevice) targetField.get(chain.getThisObject());
                    if (dev == null) return null;
                    if (securePairLink != null) securePairLink.cancelForPeer(dev.getAddress());
                    UUID uuid = (UUID) chain.getArg(0);
                    return dev.createInsecureRfcommSocketToServiceRecord(
                            uuid != null ? uuid : INSECURE_AFP_UUID);
                });
                hooked++;
            }
        }
        module.log(Log.INFO, TAG,
                "Adapted " + hooked + " OplusBluetoothDevice fast RFCOMM method(s) to standard Android RFCOMM");
    }
}

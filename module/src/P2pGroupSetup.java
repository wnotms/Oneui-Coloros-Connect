package local.tabs9.opluscompat;

import android.net.wifi.WifiAvailableChannel;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Brings up One UI's Wi-Fi Direct interface before the donor negotiates a new group. */
final class P2pGroupSetup {
    private static final String TAG = CompatSupport.TAG;
    private static final long STALE_DISCONNECT_GRACE_MS = 2000L;
    private static volatile String lastPublishedP2pMac;
    private final AtomicLong lastCreateGroupSuccessAt = new AtomicLong();

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        try {
            installChannelQuery(module, loader);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Unable to install Wi-Fi Direct channel query", error);
        }
        Class<?> adapter = Class.forName("hn.w", false, loader);
        Class<?> channelType = Class.forName("hn.l$c", false, loader);
        Class<?> wrappedChannel = Class.forName("hn.w$a", false, loader);
        Class<?> listener = Class.forName("hn.l$f", false, loader);
        Class<?> setup = Class.forName("xf.j$i", false, loader);
        Class<?> group = Class.forName("hn.i", false, loader);
        Constructor<?> wrapGroup = Class.forName("hn.q", false, loader).getConstructor(WifiP2pGroup.class);
        Method onGroup = listener.getMethod("a", group);
        Field manager = adapter.getField("c");
        Field channel = wrappedChannel.getField("a");

        module.hook(adapter.getDeclaredMethod("e", channelType, listener)).intercept(chain -> {
            Object receiver = chain.getArg(1);
            if (!setup.isInstance(receiver) || !wrappedChannel.isInstance(chain.getArg(0))) return chain.proceed();
            WifiP2pManager wifi = (WifiP2pManager) manager.get(chain.getThisObject());
            WifiP2pManager.Channel handle = (WifiP2pManager.Channel) channel.get(chain.getArg(0));
            if (wifi == null || handle == null) return chain.proceed();
            WifiP2pManager.GroupInfoListener callback = actual -> {
                try {
                    onGroup.invoke(receiver, actual == null ? null : wrapGroup.newInstance(actual));
                } catch (ReflectiveOperationException error) {
                    Log.w(TAG, "Unable to deliver Wi-Fi Direct group status", error);
                }
            };
            wifi.requestGroupInfo(handle, existing -> {
                if (existing != null) callback.onGroupInfoAvailable(existing);
                else startListening(wifi, handle, callback);
            });
            return null;
        });
        Class<?> create = Class.forName("xf.d", false, loader);
        Class<?> continuation = Class.forName("ly.d", false, loader);
        Class<?> tasks = Class.forName("dg.b", false, loader);
        Class<?> task = Class.forName("dg.a", false, loader);
        Class<?> panta = Class.forName("wf.c", false, loader);
        Field id = task.getDeclaredField("a");
        Field busy = tasks.getDeclaredField("c");
        module.hook(create.getDeclaredMethod("e", continuation)).intercept(chain -> {
            Log.i(TAG, "Original Wi-Fi Direct create coroutine");
            try {
                return chain.proceed();
            } catch (Exception error) {
                StackTraceElement[] trace = error.getStackTrace();
                Log.w(TAG, "Original Wi-Fi Direct create raised " + error.getClass().getSimpleName()
                        + (trace.length == 0 ? "" : " at " + trace[0]));
                throw error;
            }
        });
        module.hook(tasks.getDeclaredMethod("a", task)).intercept(chain -> {
            Log.i(TAG, "Original Wi-Fi Direct enqueue " + id.getInt(chain.getArg(0))
                    + ", busy=" + busy.getInt(chain.getThisObject()));
            return chain.proceed();
        });
        module.hook(panta.getDeclaredMethod("y", task)).intercept(chain -> {
            Object operation = chain.getArg(0);
            if (operation != null) Log.i(TAG, "Original Wi-Fi Direct dispatch " + id.getInt(operation));
            return chain.proceed();
        });
        Class<?> config = Class.forName("com.oplus.pantaconnect.net.wifi.p2p.a", false, loader);
        Class<?> actionListener = Class.forName("hn.l$a", false, loader);
        module.hook(adapter.getDeclaredMethod("q", channelType, config, actionListener)).intercept(chain -> {
            Log.i(TAG, "Original Wi-Fi Direct invoked platform createGroup");
            return chain.proceed();
        });
        module.hook(wrapGroup).intercept(chain -> {
            Object result = chain.proceed();
            publishP2pGroupMac((WifiP2pGroup) chain.getArg(0));
            return result;
        });
        try {
            module.hook(WifiP2pManager.class.getMethod(
                    "requestDeviceInfo",
                    WifiP2pManager.Channel.class,
                    WifiP2pManager.DeviceInfoListener.class)).intercept(chain -> {
                WifiP2pManager.DeviceInfoListener orig =
                        (WifiP2pManager.DeviceInfoListener) chain.getArg(1);
                WifiP2pManager.DeviceInfoListener wrapped = device -> {
                    if (device != null) {
                        publishP2pDeviceMac("requestDeviceInfo", device.deviceAddress);
                    }
                    if (orig != null) orig.onDeviceInfoAvailable(device);
                };
                return chain.proceed(new Object[]{chain.getArg(0), wrapped});
            });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook WifiP2pManager.requestDeviceInfo", error);
        }
        installStaleDisconnectGuard(module, loader, group);
        Log.i(TAG, "Installed the Wi-Fi Direct group setup adapter");
    }

    private void installStaleDisconnectGuard(LinkerCompat module, ClassLoader loader, Class<?> groupType) {
        try {
            Class<?> groupManager = Class.forName("wf.a", false, loader);
            Class<?> infoType = Class.forName("hn.k", false, loader);
            Method onConnectionChanged = groupManager.getDeclaredMethod(
                    "c", boolean.class, infoType, groupType);
            Method isGroupOwner = infoType.getMethod("c");
            Field statusField = groupManager.getField("b");
            Field clientsField = groupManager.getField("f");

            module.hook(onConnectionChanged).intercept(chain -> {
                Object gm = chain.getThisObject();
                boolean connected = Boolean.TRUE.equals(chain.getArg(0));
                Object info = chain.getArg(1);
                Object p2pGroup = chain.getArg(2);
                int status = statusField.getInt(gm);
                if (connected) {
                    if (info != null && p2pGroup != null
                            && Boolean.TRUE.equals(isGroupOwner.invoke(info))
                            && (status == 1 || status == 7)) {
                        lastCreateGroupSuccessAt.set(SystemClock.elapsedRealtime());
                    }
                    return chain.proceed();
                }
                if (status == 4) {
                    Map<?, ?> clients = (Map<?, ?>) clientsField.get(gm);
                    long createdAt = lastCreateGroupSuccessAt.get();
                    long elapsed = createdAt > 0 ? SystemClock.elapsedRealtime() - createdAt : Long.MAX_VALUE;
                    if ((clients == null || clients.isEmpty())
                            && elapsed >= 0 && elapsed < STALE_DISCONNECT_GRACE_MS
                            && CompatSupport.findActiveP2pIface(false) != null) {
                        Log.i(TAG, "Ignored stale P2P disconnect " + elapsed
                                + "ms after CREATE_GROUP success while P2P interface is still up");
                        return null;
                    }
                }
                return chain.proceed();
            });
            Log.i(TAG, "Installed stale post-CREATE_GROUP P2P disconnect guard");
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w(TAG, "Could not install stale P2P disconnect guard", error);
        }
    }

    private static void installChannelQuery(LinkerCompat module, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> wrapper = Class.forName("com.oplus.pantaconnect.net.wifi.e", false, loader);
        Field wifiField = HookLookup.findField(wrapper, "c", WifiManager.class, false);
        // PantaConnect's GO negotiator passes donor band 1 and compares the result
        // directly with the peer frequency in MHz. An empty list selects automatic negotiation.
        module.hook(wrapper.getDeclaredMethod("o", int.class)).intercept(chain -> {
            if (!Integer.valueOf(1).equals(chain.getArg(0))) return chain.proceed();
            WifiManager wifi = (WifiManager) wifiField.get(chain.getThisObject());
            if (wifi == null) return new int[0];
            try {
                // WifiScanner.WIFI_BAND_5_GHZ_WITH_DFS (WifiScanner is hidden in API 35).
                return wifi.getUsableChannels(6, WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO)
                        .stream().mapToInt(WifiAvailableChannel::getFrequencyMhz).toArray();
            } catch (RuntimeException e) {
                Log.w(TAG, "Wi-Fi Direct channel query unavailable; using automatic group frequency", e);
                return new int[0];
            }
        });
    }

    private static void publishP2pGroupMac(WifiP2pGroup group) {
        if (group == null) return;
        WifiP2pDevice owner = group.getOwner();
        String ownerMac = owner != null ? owner.deviceAddress : null;
        int clients = group.getClientList() != null ? group.getClientList().size() : 0;
        Log.i(TAG, "P2P group info: isGo=" + group.isGroupOwner()
                + " iface=" + group.getInterface()
                + " ownerMac=" + ownerMac + " clients=" + clients);
        if (group.isGroupOwner() && CompatSupport.isValidMac(ownerMac)) {
            publishP2pMacSetting(ownerMac);
        }
    }

    private static void publishP2pDeviceMac(String source, String mac) {
        Log.i(TAG, "P2P device info (" + source + "): mac=" + mac);
        if (CompatSupport.isValidMac(mac)) {
            publishP2pMacSetting(mac);
        }
    }

    private static void publishP2pMacSetting(String mac) {
        if (mac.equalsIgnoreCase(lastPublishedP2pMac)) return;
        if (CompatSupport.putGlobalSetting(
                CompatSupport.currentApplication(), CompatPrefs.KEY_P2P_GO_MAC, mac)) {
            lastPublishedP2pMac = mac;
            Log.i(TAG, "Published unredacted P2P GO MAC to AppSettings: " + mac);
        }
    }

    private static void startListening(WifiP2pManager wifi, WifiP2pManager.Channel channel,
                                       WifiP2pManager.GroupInfoListener callback) {
        AtomicBoolean delivered = new AtomicBoolean();
        Handler main = new Handler(Looper.getMainLooper());
        WifiP2pManager.GroupInfoListener complete = group -> {
            if (delivered.compareAndSet(false, true)) callback.onGroupInfoAvailable(group);
        };
        Runnable timeout = () -> complete.onGroupInfoAvailable(null);
        main.postDelayed(timeout, 2500);
        try {
            wifi.startListening(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    Log.i(TAG, "One UI opened Wi-Fi Direct for original group setup");
                    main.postDelayed(() -> stopListening(wifi, channel), 3000);
                    if (delivered.get()) return;
                    try {
                        wifi.requestGroupInfo(channel, complete);
                    } catch (SecurityException | IllegalArgumentException error) {
                        timeout.run();
                    }
                }

                @Override public void onFailure(int reason) {
                    Log.i(TAG, "Wi-Fi Direct listen failed: " + reason);
                    timeout.run();
                }
            });
        } catch (SecurityException | IllegalArgumentException error) {
            Log.w(TAG, "One UI rejected Wi-Fi Direct listening");
            timeout.run();
        }
    }

    private static void stopListening(WifiP2pManager wifi, WifiP2pManager.Channel channel) {
        try {
            wifi.stopListening(channel, null);
        } catch (SecurityException | IllegalArgumentException error) {
            Log.i(TAG, "Wi-Fi Direct channel closed during group setup");
        }
    }
}

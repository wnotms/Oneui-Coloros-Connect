package local.tabs9.opluscompat;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Retries an interrupted PadConnect logical Wi-Fi Direct request within its original deadline. */
final class PadP2pRetry {
    private static final String TAG = "TabS9Oplus";
    private static final int LOGICAL_CHANNEL_FAILED = -29;
    // Wait for AccessoryFramework's async REMOVE_GROUP teardown (~760 ms on SM-X710)
    // before retrying so the peer does not see the stale group and reply with -27.
    private static final long RETRY_DELAY_MS = 1600;
    private static final long RETRY_WINDOW_MS = 14000;

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        String sdk = "com.oplus.pantaconnect.sdk.connectionservice.connection.";
        Class<?> displayDevice = Class.forName(sdk + "DisplayDevice", false, loader);
        Class<?> optionsType = Class.forName(sdk + "GlobalDeviceConnectOptions", false, loader);
        Class<?> wrapper = Class.forName("com.oplus.sdp.ta.i", false, loader);
        Class<?> callback = Class.forName("com.oplus.sdp.ta.i$g", false, loader);
        Class<?> remoteException = Class.forName(
                "com.oplus.pantaconnect.sdk.exception.ServerRemoteException", false, loader);
        Class<?> linkManager = Class.forName("com.oplus.padconnect.linkmanager.LinkManager", false, loader);
        Method getManager = linkManager.getDeclaredMethod("q");
        Field timeout = linkManager.getDeclaredField("n");
        Field actions = linkManager.getDeclaredField("h");
        Method request = wrapper.getDeclaredMethod("d", displayDevice, optionsType);
        Method onFailure = callback.getDeclaredMethod("onConnectionFailure", displayDevice, Throwable.class);
        Method getId = displayDevice.getDeclaredMethod("getProtocolDeviceId");
        Method getTypes = displayDevice.getDeclaredMethod("getConnectedTypes");
        Method getConnection = optionsType.getDeclaredMethod("getConnectionType");
        Method getChannel = optionsType.getDeclaredMethod("getChannelType");
        Method getErrorCode = remoteException.getMethod("getCode");
        Handler main = new Handler(Looper.getMainLooper());
        AtomicReference<Attempt> pending = new AtomicReference<>();

        module.hook(request).intercept(chain -> {
            Object device = chain.getArg(0);
            Object options = chain.getArg(1);
            if (device == null || options == null || !"P2P".equals(String.valueOf(getConnection.invoke(options)))
                    || !"CHANNEL_TYPE_LOGICAL".equals(String.valueOf(getChannel.invoke(options)))) {
                return chain.proceed();
            }
            if (((List<?>) getTypes.invoke(device)).stream().noneMatch(type -> "SPP_INSECURE".equals(String.valueOf(type)))) {
                return chain.proceed();
            }
            Object manager = getManager.invoke(null);
            Object deadline = timeout.get(manager);
            String peer = (String) getId.invoke(device);
            Attempt current = pending.get();
            if (deadline != null && peer != null && !peer.isEmpty() && isFileOrMirror(actions.get(manager))
                    && (current == null || !current.peer.equals(peer) || current.deadline != deadline)) {
                pending.set(new Attempt(chain.getThisObject(), options, peer, deadline));
            }
            return chain.proceed();
        });

        module.hook(onFailure).intercept(chain -> {
            Attempt active = pending.get();
            Object device = chain.getArg(0);
            Throwable failure = (Throwable) chain.getArg(1);
            Throwable cause = failure == null ? null : failure.getCause();
            if (active == null || device == null || !remoteException.isInstance(cause)
                    || (Integer) getErrorCode.invoke(cause) != LOGICAL_CHANNEL_FAILED
                    || !active.peer.equals(getId.invoke(device))) return chain.proceed();
            if (SystemClock.elapsedRealtime() - active.created > RETRY_WINDOW_MS) {
                return chain.proceed();
            }
            Object manager = getManager.invoke(null);
            if (timeout.get(manager) != active.deadline || !isFileOrMirror(actions.get(manager))
                    || !active.retried.compareAndSet(false, true)) return chain.proceed();
            Object originalCallback = chain.getThisObject();
            if (!main.postDelayed(() -> {
                try {
                    if (pending.get() != active || timeout.get(manager) != active.deadline
                            || !isFileOrMirror(actions.get(manager))) return;
                    Log.i(TAG, "Retrying the original PadConnect logical channel after error -29");
                    request.invoke(active.wrapper, device, active.options);
                } catch (ReflectiveOperationException error) {
                    Log.w(TAG, "Could not retry the PadConnect logical channel", error);
                    try {
                        onFailure.invoke(originalCallback, device, failure);
                    } catch (ReflectiveOperationException deliveryError) {
                        Log.w(TAG, "Could not deliver the original logical channel failure", deliveryError);
                    }
                }
            }, RETRY_DELAY_MS)) return chain.proceed();
            return null;
        });
        Log.i(TAG, "Installed bounded PadConnect logical-channel retry");
    }

    private static boolean isFileOrMirror(Object actions) {
        List<?> active = (List<?>) actions;
        return active.contains("P2P_CONNECT_BY_START_MIRROR") || active.contains("P2P_CONNECT_BY_MATERIAL_FLOW");
    }

    private static final class Attempt {
        final Object wrapper;
        final Object options;
        final String peer;
        final Object deadline;
        final long created = SystemClock.elapsedRealtime();
        final AtomicBoolean retried = new AtomicBoolean();

        Attempt(Object wrapper, Object options, String peer, Object deadline) {
            this.wrapper = wrapper;
            this.options = options;
            this.peer = peer;
            this.deadline = deadline;
        }
    }
}

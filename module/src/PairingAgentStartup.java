package local.tabs9.opluscompat;

import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/** Lets the donor finish registering its own pairing agent on a cold start. */
final class PairingAgentStartup {
    private static final String TAG = "TabS9Oplus";
    private static final long STARTUP_WINDOW_MS = 12000;
    private static final long REGISTRATION_TIMEOUT_MS = 750;

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> coordinator = Class.forName("kc.o", false, loader);
        Class<?> options = Class.forName("kc.x", false, loader);
        Class<?> client = Class.forName("kc.a", false, loader);
        Class<?> continuation = Class.forName("ly.d", false, loader);
        Field activeAgents = coordinator.getField("c");
        Field requestedAgent = options.getField("a");
        Field agentId = client.getField("a");
        Field agentPackage = client.getField("d");
        Method agentKey = Class.forName("kc.b", false, loader).getDeclaredMethod("a", client);
        long installedAt = SystemClock.elapsedRealtime();

        module.hook(coordinator.getDeclaredMethod("c", options, continuation)).intercept(chain -> {
            Object request = chain.getArg(0);
            if (request == null || Looper.myLooper() == Looper.getMainLooper()
                    || SystemClock.elapsedRealtime() - installedAt > STARTUP_WINDOW_MS) return chain.proceed();
            Object agent = requestedAgent.get(request);
            if (agent == null || !"accept-active_connection".equals(agentId.get(agent))
                    || !"com.heytap.accessory".equals(agentPackage.get(agent))) return chain.proceed();
            Map<?, ?> agents = (Map<?, ?>) activeAgents.get(chain.getThisObject());
            Object key = agentKey.invoke(null, agent);
            if (agents.containsKey(key)) return chain.proceed();

            // Binder advertising can reach this worker while AccessoryFramework is still
            // registering on other workers. Use the same map the OEM accept path checks.
            long deadline = SystemClock.elapsedRealtime() + REGISTRATION_TIMEOUT_MS;
            try {
                while (!agents.containsKey(key) && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(15);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            Log.i(TAG, agents.containsKey(key)
                    ? "Pairing waited for the original connection agent"
                    : "Original connection agent still unavailable after startup wait");
            return chain.proceed();
        });
    }
}

package local.tabs9.opluscompat;

import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;

/** Delivers the OEM's established P2P channel to its pending same-peer P2P-over-RFCOMM accept. */
final class P2pMirrorCompletion {
    private static final String TAG = "TabS9Oplus";
    private final Map<Object, String> waiting = new WeakHashMap<>();

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> accept = Class.forName("qc.a", false, loader);
        Class<?> options = Class.forName("kc.x", false, loader);
        Class<?> agent = Class.forName("kc.a", false, loader);
        Class<?> agentLinks = Class.forName("kc.k", false, loader);
        Class<?> link = Class.forName("kc.d", false, loader);
        Class<?> response = Class.forName("kc.h0", false, loader);
        Class<?> peer = Class.forName("vc.w", false, loader);
        Class<?> connector = Class.forName("rc.j", false, loader);
        Class<?> continuation = Class.forName("ly.d", false, loader);
        Method keyFor = Class.forName("kc.b", false, loader).getDeclaredMethod("a", agent);
        Method encodePeer = Class.forName("gc.a", false, loader).getDeclaredMethod("b", byte[].class);
        Method connected = Class.forName("qc.a$i", false, loader)
                .getDeclaredMethod("b", String.class, response, peer);
        Method isConnected = link.getDeclaredMethod("b");
        Method getPeer = link.getDeclaredMethod("a");
        Field acceptOptions = accept.getField("e");
        Field listener = accept.getField("j");
        Field requestedAgent = options.getField("a");
        Field requestedPeer = options.getField("b");
        Field requestedAction = options.getField("d");
        Field requestedConnector = options.getField("h");
        Field sourceAgent = agentLinks.getField("a");
        Field agentName = agent.getField("a");
        Field agentPackage = agent.getField("d");
        Field linkConnector = link.getField("a");
        Field linkResponse = link.getField("c");
        Field responseAction = response.getField("f");
        Field peerId = peer.getField("b");
        Object p2p = connector.getField("f").get(null);
        ThreadLocal<Boolean> nativeChannelCallback = new ThreadLocal<>();
        Method channelCallback = Class.forName("kc.o$r", false, loader).getDeclaredMethod("invoke", Object.class);

        module.hook(accept.getDeclaredMethod("h", continuation)).intercept(chain -> {
            Object attempt = chain.getThisObject();
            Object opts = acceptOptions.get(attempt);
            Object dst = requestedAgent.get(opts);
            String dvd = (String) requestedPeer.get(opts);
            if (dvd != null && !dvd.isEmpty() && requestedConnector.get(opts) == p2p
                    && "CONNECT_CHANNEL_ONLY".equals(String.valueOf(requestedAction.get(opts)))
                    && "accept-active_connection".equals(agentName.get(dst))
                    && "com.heytap.accessory".equals(agentPackage.get(dst))) {
                synchronized (waiting) {
                    waiting.put(attempt, dvd);
                }
            }
            return chain.proceed();
        });
        module.hook(accept.getDeclaredMethod("close")).intercept(chain -> {
            synchronized (waiting) {
                waiting.remove(chain.getThisObject());
            }
            return chain.proceed();
        });
        module.hook(channelCallback).intercept(chain -> {
            if (!peer.isInstance(chain.getArg(0)) || Boolean.TRUE.equals(nativeChannelCallback.get())) {
                return chain.proceed();
            }
            nativeChannelCallback.set(true);
            try {
                return chain.proceed();
            } finally {
                nativeChannelCallback.remove();
            }
        });
        module.hook(agentLinks.getDeclaredMethod("a", link)).intercept(chain -> {
            Object result = chain.proceed();
            Object established = chain.getArg(0);
            if (!Boolean.TRUE.equals(nativeChannelCallback.get()) || linkConnector.get(established) != p2p
                    || !Boolean.TRUE.equals(isConnected.invoke(established))) return result;
            Object remote = getPeer.invoke(established);
            Object nativeResult = linkResponse.get(established);
            if (remote == null || nativeResult == null
                    || !"CONNECT_CHANNEL_ONLY".equals(String.valueOf(responseAction.get(nativeResult)))) return result;
            String connectedPeer = (String) encodePeer.invoke(null, (Object) (byte[]) peerId.get(remote));
            if (connectedPeer == null || connectedPeer.isEmpty()) return result;
            Object originalAgent = sourceAgent.get(chain.getThisObject());
            ArrayList<Object> candidates = new ArrayList<>();
            synchronized (waiting) {
                for (Map.Entry<Object, String> entry : waiting.entrySet()) {
                    if (connectedPeer.equals(entry.getValue())) candidates.add(entry.getKey());
                }
            }
            for (Object attempt : candidates) {
                Object dst = requestedAgent.get(acceptOptions.get(attempt));
                String wantedKey = (String) keyFor.invoke(null, dst);
                if (wantedKey.equals(keyFor.invoke(null, originalAgent))) continue;
                synchronized (waiting) {
                    if (waiting.remove(attempt) == null) continue;
                }
                try {
                    connected.invoke(listener.get(attempt), wantedKey, nativeResult, remote);
                    Log.i(TAG, "Delivered the established P2P channel to its same-peer accept");
                } catch (ReflectiveOperationException error) {
                    Log.w(TAG, "Could not deliver the established P2P channel", error);
                }
            }
            return result;
        });
        installAlreadyConnectedAcceptDelivery(module, loader, agent, connector, keyFor, agentName, agentPackage, p2p);
        Log.i(TAG, "Installed the same-peer P2P completion adapter");
    }

    private static void installAlreadyConnectedAcceptDelivery(
            LinkerCompat module,
            ClassLoader loader,
            Class<?> agent,
            Class<?> connector,
            Method keyFor,
            Field agentName,
            Field agentPackage,
            Object p2p) throws ReflectiveOperationException {
        Class<?> transportProxy = Class.forName("ot.e", false, loader);
        Class<?> cacheType = Class.forName("ot.d", false, loader);
        Class<?> requestType = Class.forName("kc.y", false, loader);
        Class<?> callbackType = Class.forName("ed.c", false, loader);
        Class<?> accessoryType = Class.forName("qg.a", false, loader);
        Method acceptConnection = transportProxy.getDeclaredMethod("d", requestType);
        Method findAccessory = transportProxy.getDeclaredMethod("g", byte[].class, connector);
        Method getEventCallback = cacheType.getDeclaredMethod("f", String.class);
        Method onAccessoryConnected = callbackType.getDeclaredMethod("a", accessoryType);
        Field cacheField = transportProxy.getField("a");
        Field reqAgent = requestType.getField("b");
        Field reqTransportType = requestType.getField("c");
        Field reqPeerDvd = requestType.getField("e");
        Field reqOpenMode = requestType.getField("l");

        module.hook(acceptConnection).intercept(chain -> {
            Object result = chain.proceed();
            Object req = chain.getArg(0);
            if (req == null || reqTransportType.getInt(req) != 1) return result;
            if (!"CONNECT_CHANNEL_ONLY".equals(String.valueOf(reqOpenMode.get(req)))) return result;
            Object client = reqAgent.get(req);
            if (client == null
                    || !"accept-active_connection".equals(agentName.get(client))
                    || !"com.heytap.accessory".equals(agentPackage.get(client))) return result;
            String dvd = (String) reqPeerDvd.get(req);
            byte[] dvdBytes = CompatSupport.decodeHex(dvd);
            if (dvdBytes == null) return result;

            Object proxy = chain.getThisObject();
            Object existing = findAccessory.invoke(proxy, dvdBytes, p2p);
            if (existing == null) return result;
            String cliK = (String) keyFor.invoke(null, client);
            Object cache = cacheField.get(proxy);
            Object callback = cache == null ? null : getEventCallback.invoke(cache, cliK);
            if (callback != null) {
                Log.i(TAG, "Delivered already-connected P2P accessory to accept-active_connection");
                onAccessoryConnected.invoke(callback, existing);
            }
            return result;
        });
    }
}

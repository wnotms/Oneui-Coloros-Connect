package local.tabs9.opluscompat;

import android.bluetooth.BluetoothAdapter;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

/** Lets AccessoryFramework retry its own stalled automatic Bluetooth connection. */
final class SenselessReconnect {
    private static final String TAG = "TabS9Oplus";
    private static final long DUPLICATE_WINDOW_MS = 12000;
    private static final long OUTGOING_PRIORITY_MS = 35000;
    private static final long STALE_PAIR_RECORD_MS = 15000;
    private final WeakHashMap<Object, Long> firstDuplicate = new WeakHashMap<>();
    private final WeakHashMap<Object, Long> pairRecordCreatedAt = new WeakHashMap<>();

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        // AccessoryFramework 15.6.45: RealConnectionScheduler and its ConnectionTask.
        Class<?> scheduler = Class.forName("bd.c", false, loader);
        Class<?> task = Class.forName("bd.b", false, loader);
        Class<?> options = Class.forName("kc.x", false, loader);
        Class<?> agent = Class.forName("kc.a", false, loader);
        Class<?> job = Class.forName("fz.k1", false, loader);
        Class<?> connector = Class.forName("rc.j", false, loader);
        Method isDuplicate = HookLookup.findDeclaredMethod(scheduler, "b", boolean.class, options);
        Method sameConnection = HookLookup.findDeclaredMethod(
                Class.forName("g2.a", false, loader), "C", boolean.class, options, options);
        Field runningTask = HookLookup.findField(scheduler, "d", task, false);
        Field runningOptions = HookLookup.findField(task, "c", options, false);
        Field deferred = HookLookup.findField(task, "f", job, false);
        Field optionsAgent = HookLookup.findField(options, "a", agent, false);
        Field agentId = HookLookup.findField(agent, "a", String.class, false);
        Field optionsConnector = HookLookup.findField(options, "h", connector, false);
        Object rfcomm = connector.getField("e").get(null);
        Method isActive = job.getMethod("isActive");
        Method cancel = HookLookup.findMethod(job, "d", void.class, CancellationException.class);

        module.hook(isDuplicate).intercept(chain -> {
            Object result = chain.proceed();
            if (!Boolean.TRUE.equals(result)) return result;
            Object instance = chain.getThisObject();
            Object running = runningTask.get(instance);
            if (running == null) return result;
            Object current = runningOptions.get(running);
            Object incoming = chain.getArg(0);
            if (optionsConnector.get(current) != rfcomm || optionsConnector.get(incoming) != rfcomm
                    || !"open-senseless".equals(agentId.get(optionsAgent.get(current)))
                    || !"open-senseless".equals(agentId.get(optionsAgent.get(incoming)))
                    || !Boolean.TRUE.equals(sameConnection.invoke(null, current, incoming))) return result;

            Object activeJob = deferred.get(running);
            if (activeJob == null || !Boolean.TRUE.equals(isActive.invoke(activeJob))) return result;
            if (retryDue(running) && runningTask.get(instance) == running
                    && Boolean.TRUE.equals(isActive.invoke(activeJob))) {
                // Let the OEM scheduler unwind the coroutine and release its queue normally.
                cancel.invoke(activeJob, new CancellationException("Automatic reconnect stalled"));
                Log.i(TAG, "Cancelled a stalled automatic Bluetooth connection after repeated discovery");
            }
            return result;
        });
        preferOutgoingOnCollision(module, loader, rfcomm);
        Log.i(TAG, "Installed automatic reconnect recovery");
    }

    private void preferOutgoingOnCollision(LinkerCompat module, ClassLoader loader, Object rfcomm)
            throws ReflectiveOperationException {
        Class<?> conflict = Class.forName("zc.d1", false, loader);
        Class<?> request = Class.forName("vc.t0", false, loader);
        Class<?> device = Class.forName("vc.w", false, loader);
        Class<?> pairRole = Class.forName("vc.y0", false, loader);
        Class<?> result = Class.forName("vc.a", false, loader);
        Field inFlight = conflict.getField("a");
        Field trigger = request.getField("j");
        Field advertisement = request.getField("w");
        Field handshake = request.getField("c");
        Field transport = request.getField("d");
        Field role = request.getField("e");
        Field peer = request.getField("a");
        Field deviceId = device.getField("b");
        Method peerAddress = request.getDeclaredMethod("d");
        Object gatt = Class.forName("rc.j", false, loader).getField("c").get(null);
        Object seeker = pairRole.getField("c").get(null);
        Object cancelOutgoing = result.getField("d").get(null);
        Object keepBoth = result.getField("b").get(null);
        AtomicReference<RecentPair> lastOutgoing = new AtomicReference<>();

        module.hook(conflict.getDeclaredMethod("e", request)).intercept(chain -> {
            Object pair = chain.getArg(0);
            if (pair != null) {
                synchronized (pairRecordCreatedAt) {
                    pairRecordCreatedAt.put(pair, SystemClock.elapsedRealtime());
                }
                if (role.get(pair) == seeker && trigger.getInt(pair) == 0 && transport.get(pair) == rfcomm) {
                    lastOutgoing.set(new RecentPair(pair, SystemClock.elapsedRealtime()));
                }
            }
            return chain.proceed();
        });

        module.hook(conflict.getDeclaredMethod("g", request)).intercept(chain -> {
            Object pair = chain.getArg(0);
            if (pair != null) {
                synchronized (pairRecordCreatedAt) {
                    pairRecordCreatedAt.remove(pair);
                }
                RecentPair latest = lastOutgoing.get();
                if (latest != null && latest.request == pair) {
                    lastOutgoing.compareAndSet(latest, null);
                }
            }
            return chain.proceed();
        });

        module.hook(conflict.getDeclaredMethod("a", request)).intercept(chain -> {
            pruneStalePairRecords((Map<?, ?>) inFlight.get(chain.getThisObject()));
            return chain.proceed();
        });

        module.hook(conflict.getDeclaredMethod("d", request)).intercept(chain -> {
            pruneStalePairRecords((Map<?, ?>) inFlight.get(chain.getThisObject()));
            Object decision = chain.proceed();
            Object incoming = chain.getArg(0);
            // The donor initializes incoming activeTrigger to 1 before it knows the pairing agent.
            // The advertising mode has already been set from the actual incoming listener.
            if (decision != cancelOutgoing || advertisement.getInt(incoming) != 0
                    || handshake.get(incoming) != gatt) return decision;
            Object remote = peer.get(incoming);
            byte[] id = (byte[]) deviceId.get(remote);
            String address = (String) peerAddress.invoke(incoming);
            RecentPair latest = lastOutgoing.get();
            if (latest == null) return decision;
            if (SystemClock.elapsedRealtime() - latest.started > OUTGOING_PRIORITY_MS) return decision;
            int outgoingCount = 0;
            boolean latestInFlight = false;
            for (Object local : ((Map<?, ?>) inFlight.get(chain.getThisObject())).values()) {
                if (role.get(local) != seeker || trigger.getInt(local) != 0
                        || handshake.get(local) != gatt || transport.get(local) != rfcomm) continue;
                outgoingCount++;
                if (latest.request != local) continue;
                latestInFlight = true;
                Object target = peer.get(local);
                boolean sameDeviceId = id != null && id.length > 0 && Arrays.equals(id, (byte[]) deviceId.get(target));
                boolean sameAddress = address != null && BluetoothAdapter.checkBluetoothAddress(address)
                        && address.equalsIgnoreCase((String) peerAddress.invoke(local));
                if (sameDeviceId || sameAddress) {
                    Log.i(TAG, "Preserved the outgoing automatic connection during a same-peer collision");
                    return keepBoth;
                }
            }
            // The first automatic decision can precede peer identification. Keep the only
            // outstanding outgoing handshake until the normal GATT connection window ends.
            if (latestInFlight && outgoingCount == 1 && (id == null || id.length == 0)) {
                Log.i(TAG, "Preserved the sole outgoing automatic connection during an automatic collision");
                return keepBoth;
            }
            return decision;
        });
    }

    private void pruneStalePairRecords(Map<?, ?> records) {
        if (records == null || records.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        java.util.ArrayList<Object> staleKeys = new java.util.ArrayList<>();
        synchronized (pairRecordCreatedAt) {
            for (Map.Entry<?, ?> entry : records.entrySet()) {
                Object value = entry.getValue();
                Long created = pairRecordCreatedAt.get(value);
                if (created == null) {
                    pairRecordCreatedAt.put(value, now);
                } else if (now - created > STALE_PAIR_RECORD_MS) {
                    staleKeys.add(entry.getKey());
                    pairRecordCreatedAt.remove(value);
                }
            }
        }
        for (Object key : staleKeys) {
            records.remove(key);
            Log.i(TAG, "Pruned stale PairConflictProcessor record: " + key);
        }
    }

    private static final class RecentPair {
        final Object request;
        final long started;

        RecentPair(Object request, long started) {
            this.request = request;
            this.started = started;
        }
    }

    private boolean retryDue(Object running) {
        synchronized (firstDuplicate) {
            long now = SystemClock.elapsedRealtime();
            Long since = firstDuplicate.get(running);
            if (since == null) {
                firstDuplicate.put(running, now);
                return false;
            }
            if (now - since < DUPLICATE_WINDOW_MS) return false;
            firstDuplicate.put(running, Long.MAX_VALUE);
            return true;
        }
    }
}

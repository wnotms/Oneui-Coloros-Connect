package local.tabs9.opluscompat;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanSettings;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;

/**
 * Prevents Android 15's 5-scans-per-30s BLE throttle (status=6, SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
 * from silently killing AccessoryFramework's BLE scanner for 3 hours on Samsung One UI 7.
 *
 * AccessoryFramework pauses and resumes its BLE scan (~15 ms gap) on every GATT connection attempt.
 * On ColorOS com.heytap.accessory is exempted from the scan throttle; on One UI 7 the 6th startScan
 * in 30 s fails silently (AOSP BluetoothLeScanner swallows status=6 without calling onScanFailed),
 * leaving BleScanStateMachine stuck in ACTIVE with no scan running.
 */
final class BleScanThrottleGuard {
    private static final String TAG = "TabS9Oplus";
    private static final int MAX_STARTS_PER_WINDOW = 4;
    private static final long WINDOW_MS = 31500L;
    private static final long DEFERRED_STOP_MS = 1500L;
    private static final long EXTRA_MARGIN_MS = 250L;

    private final Object lock = new Object();
    private final IdentityHashMap<ScanCallback, Entry> entries = new IdentityHashMap<>();
    private final ArrayDeque<Long> realStartTimes = new ArrayDeque<>();
    private final ThreadLocal<Boolean> bypass = new ThreadLocal<>();
    private final Handler handler;

    BleScanThrottleGuard() {
        HandlerThread thread = new HandlerThread("TabS9BleScanGuard");
        thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    void install(LinkerCompat module) throws ReflectiveOperationException {
        Method startScan = BluetoothLeScanner.class.getMethod(
                "startScan", List.class, ScanSettings.class, ScanCallback.class);
        Method stopScan = BluetoothLeScanner.class.getMethod("stopScan", ScanCallback.class);

        module.hook(startScan).intercept(chain -> {
            if (Boolean.TRUE.equals(bypass.get())) return chain.proceed();
            ScanCallback callback = (ScanCallback) chain.getArg(2);
            if (callback == null) return chain.proceed();
            BluetoothLeScanner scanner = (BluetoothLeScanner) chain.getThisObject();
            @SuppressWarnings("unchecked")
            List<ScanFilter> rawFilters = (List<ScanFilter>) chain.getArg(0);
            List<ScanFilter> filters = rawFilters == null ? null : new ArrayList<>(rawFilters);
            ScanSettings settings = (ScanSettings) chain.getArg(1);
            handleStart(scanner, filters, settings, callback);
            return null;
        });

        module.hook(stopScan).intercept(chain -> {
            if (Boolean.TRUE.equals(bypass.get())) return chain.proceed();
            ScanCallback callback = (ScanCallback) chain.getArg(0);
            if (callback == null) return chain.proceed();
            BluetoothLeScanner scanner = (BluetoothLeScanner) chain.getThisObject();
            handleStop(scanner, callback);
            return null;
        });

        Log.i(TAG, "Installed BLE scan throttle guard (max " + MAX_STARTS_PER_WINDOW
                + " starts/" + WINDOW_MS + "ms, coalesce " + DEFERRED_STOP_MS + "ms)");
    }

    private void handleStart(BluetoothLeScanner scanner, List<ScanFilter> filters,
            ScanSettings settings, ScanCallback callback) {
        synchronized (lock) {
            if (!isBluetoothEnabled()) {
                resetAllLocked();
                invokeRealStartLocked(null, scanner, filters, settings, callback);
                return;
            }
            Entry entry = entries.get(callback);
            if (entry == null) {
                entry = new Entry(callback);
                entries.put(callback, entry);
            }
            cancelPendingStartLocked(entry);

            if (entry.active && entry.scanner == scanner
                    && sameConfig(entry.activeFilters, filters, entry.activeSettings, settings)) {
                cancelPendingStopLocked(entry);
                Log.i(TAG, "Coalesced redundant BLE scan restart (kept active scan)");
                return;
            }

            long now = SystemClock.elapsedRealtime();
            long delayMs = computeDelayMsLocked(now);
            if (delayMs <= 0L) {
                cancelPendingStopLocked(entry);
                if (entry.active) {
                    invokeRealStopLocked(entry);
                }
                invokeRealStartLocked(entry, scanner, filters, settings, callback);
                return;
            }

            // Defer start until a rolling-window slot opens. Keep any existing scan alive
            // (cancel its pending stop) until the new config actually takes over.
            cancelPendingStopLocked(entry);
            final Entry target = entry;
            target.pendingScanner = scanner;
            target.pendingFilters = filters;
            target.pendingSettings = settings;
            Runnable task = new Runnable() {
                @Override
                public void run() {
                    synchronized (lock) {
                        if (target.pendingStart != this) return;
                        target.pendingStart = null;
                        BluetoothLeScanner s = target.pendingScanner;
                        List<ScanFilter> f = target.pendingFilters;
                        ScanSettings st = target.pendingSettings;
                        target.pendingScanner = null;
                        target.pendingFilters = null;
                        target.pendingSettings = null;
                        if (s == null || !isBluetoothEnabled()) {
                            if (!isBluetoothEnabled()) resetAllLocked();
                            return;
                        }
                        long current = SystemClock.elapsedRealtime();
                        long remaining = computeDelayMsLocked(current);
                        if (remaining > 0L) {
                            target.pendingScanner = s;
                            target.pendingFilters = f;
                            target.pendingSettings = st;
                            target.pendingStart = this;
                            handler.postDelayed(this, remaining);
                            return;
                        }
                        if (target.active) {
                            invokeRealStopLocked(target);
                        }
                        invokeRealStartLocked(target, s, f, st, target.callback);
                    }
                }
            };
            target.pendingStart = task;
            Log.i(TAG, "Pacing BLE startScan by " + delayMs + "ms to avoid Android 5/30s scan throttle");
            handler.postDelayed(task, delayMs);
        }
    }

    private void handleStop(BluetoothLeScanner scanner, ScanCallback callback) {
        synchronized (lock) {
            Entry entry = entries.get(callback);
            if (entry == null) {
                invokeRealStopDirect(scanner, callback);
                return;
            }
            cancelPendingStartLocked(entry);
            if (!entry.active) {
                cancelPendingStopLocked(entry);
                if (entry.pendingStart == null) {
                    entries.remove(callback);
                }
                return;
            }
            if (!isBluetoothEnabled()) {
                cancelPendingStopLocked(entry);
                invokeRealStopLocked(entry);
                entries.remove(callback);
                return;
            }
            cancelPendingStopLocked(entry);
            final Entry target = entry;
            Runnable task = new Runnable() {
                @Override
                public void run() {
                    synchronized (lock) {
                        if (target.pendingStop != this) return;
                        target.pendingStop = null;
                        if (target.active) {
                            invokeRealStopLocked(target);
                        }
                        if (!target.active && target.pendingStart == null) {
                            entries.remove(target.callback);
                        }
                    }
                }
            };
            target.pendingStop = task;
            handler.postDelayed(task, DEFERRED_STOP_MS);
        }
    }

    private long computeDelayMsLocked(long now) {
        while (!realStartTimes.isEmpty() && now - realStartTimes.peekFirst() >= WINDOW_MS) {
            realStartTimes.pollFirst();
        }
        if (realStartTimes.size() < MAX_STARTS_PER_WINDOW) {
            return 0L;
        }
        long oldest = realStartTimes.peekFirst();
        long wait = (oldest + WINDOW_MS) - now + EXTRA_MARGIN_MS;
        return Math.max(wait, EXTRA_MARGIN_MS);
    }

    private void invokeRealStartLocked(Entry entry, BluetoothLeScanner scanner,
            List<ScanFilter> filters, ScanSettings settings, ScanCallback callback) {
        bypass.set(Boolean.TRUE);
        try {
            scanner.startScan(filters, settings, callback);
            realStartTimes.addLast(SystemClock.elapsedRealtime());
            if (entry != null) {
                entry.scanner = scanner;
                entry.activeFilters = filters;
                entry.activeSettings = settings;
                entry.active = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "BLE startScan threw: " + t);
            if (entry != null) {
                entry.active = false;
            }
        } finally {
            bypass.remove();
        }
    }

    private void invokeRealStopLocked(Entry entry) {
        BluetoothLeScanner s = entry.scanner;
        entry.active = false;
        entry.activeFilters = null;
        entry.activeSettings = null;
        if (s != null) {
            invokeRealStopDirect(s, entry.callback);
        }
    }

    private void invokeRealStopDirect(BluetoothLeScanner scanner, ScanCallback callback) {
        bypass.set(Boolean.TRUE);
        try {
            scanner.stopScan(callback);
        } catch (Throwable t) {
            Log.w(TAG, "BLE stopScan threw: " + t);
        } finally {
            bypass.remove();
        }
    }

    private void cancelPendingStopLocked(Entry entry) {
        if (entry.pendingStop != null) {
            handler.removeCallbacks(entry.pendingStop);
            entry.pendingStop = null;
        }
    }

    private void cancelPendingStartLocked(Entry entry) {
        if (entry.pendingStart != null) {
            handler.removeCallbacks(entry.pendingStart);
            entry.pendingStart = null;
            entry.pendingScanner = null;
            entry.pendingFilters = null;
            entry.pendingSettings = null;
        }
    }

    private void resetAllLocked() {
        for (Entry entry : entries.values()) {
            cancelPendingStopLocked(entry);
            cancelPendingStartLocked(entry);
            entry.active = false;
            entry.activeFilters = null;
            entry.activeSettings = null;
        }
        entries.clear();
    }

    private static boolean isBluetoothEnabled() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            return adapter != null && adapter.isEnabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean sameConfig(List<ScanFilter> f1, List<ScanFilter> f2,
            ScanSettings s1, ScanSettings s2) {
        if (!Objects.equals(f1, f2)) return false;
        if (s1 == s2) return true;
        if (s1 == null || s2 == null) return false;
        return s1.getScanMode() == s2.getScanMode()
                && s1.getCallbackType() == s2.getCallbackType()
                && s1.getScanResultType() == s2.getScanResultType()
                && s1.getReportDelayMillis() == s2.getReportDelayMillis()
                && s1.getLegacy() == s2.getLegacy()
                && s1.getPhy() == s2.getPhy();
    }

    private static final class Entry {
        final ScanCallback callback;
        BluetoothLeScanner scanner;
        List<ScanFilter> activeFilters;
        ScanSettings activeSettings;
        boolean active;
        Runnable pendingStop;
        Runnable pendingStart;
        BluetoothLeScanner pendingScanner;
        List<ScanFilter> pendingFilters;
        ScanSettings pendingSettings;

        Entry(ScanCallback callback) {
            this.callback = callback;
        }
    }
}

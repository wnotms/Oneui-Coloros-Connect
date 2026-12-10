package local.tabs9.opluscompat;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Adaptive BLE scan power optimizer & Android 15 throttle guard for com.heytap.accessory.
 *
 * 1. Prevents Android 15's 5-scans-per-30s BLE throttle (status=6,
 *    SCAN_FAILED_SCANNING_TOO_FREQUENTLY) from silently killing AccessoryFramework's BLE scanner
 *    for 3 hours on Samsung One UI 7.
 * 2. Dramatically reduces standby BLE radio drain (~10x on Tab S9) without impairing discovery,
 *    auto-reconnect, or multi-device switching:
 *    - When a peer phone is already connected and no explicit fast-discovery burst is active,
 *      downgrades background scans to SCAN_MODE_OPPORTUNISTIC (0% extra radio duty cycle).
 *    - When disconnected and screen is OFF, rewrites LOW_POWER/BALANCED (5.13% / 19.9% duty) to
 *      Samsung One UI's SEM_SCAN_MODE_CUSTOM (30ms window / 6000ms interval = 0.50% duty, >10x
 *      lower radio power) while preserving hardware-offloaded APCF filters in the BT controller.
 *    - When disconnected and screen is ON, honors the original fast mode for a 10s discovery
 *      burst (instant reconnect on unlock or PadConnect open), then steps down to SEM_SCAN_MODE_CUSTOM
 *      (55ms / 5000ms = 1.10% duty, 18x lower than BALANCED 19.9%) until the next burst.
 *    - Explicit LOW_LATENCY scans (e.g. PadConnect UI / QR pairing / switching to a second phone)
 *      trigger a 10s fast burst even while already connected.
 */
final class BleScanThrottleGuard {
    private static final String TAG = "TabS9Oplus";
    private static final int MAX_STARTS_PER_WINDOW = 4;
    private static final long WINDOW_MS = 31500L;
    private static final long DEFERRED_STOP_MS = 1500L;
    private static final long EXTRA_MARGIN_MS = 250L;

    static final int SEM_SCAN_MODE_CUSTOM = 100;
    private static final int SCAN_MODE_AMBIENT_DISCOVERY = 3;
    static final int SCREEN_OFF_INTERVAL_MS = 6000;
    static final int SCREEN_OFF_WINDOW_MS = 30;
    static final int SCREEN_ON_IDLE_INTERVAL_MS = 5000;
    static final int SCREEN_ON_IDLE_WINDOW_MS = 55;
    static final long FAST_BURST_MS = 10000L;

    private static final int ACTION_PEER_ATTACHED = 114;
    private static final int ACTION_PEER_DETACHED = 115;

    static final class ScanPowerProfile {
        final int scanMode;
        final int customIntervalMs;
        final int customWindowMs;

        ScanPowerProfile(int scanMode, int customIntervalMs, int customWindowMs) {
            this.scanMode = scanMode;
            this.customIntervalMs = customIntervalMs;
            this.customWindowMs = customWindowMs;
        }

        boolean isCustom() {
            return scanMode == SEM_SCAN_MODE_CUSTOM
                    && customIntervalMs >= customWindowMs
                    && customWindowMs > 0;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ScanPowerProfile)) return false;
            ScanPowerProfile other = (ScanPowerProfile) o;
            return scanMode == other.scanMode
                    && customIntervalMs == other.customIntervalMs
                    && customWindowMs == other.customWindowMs;
        }

        @Override
        public int hashCode() {
            return Objects.hash(scanMode, customIntervalMs, customWindowMs);
        }

        @Override
        public String toString() {
            if (isCustom()) {
                return "CUSTOM(" + customWindowMs + "ms/" + customIntervalMs + "ms)";
            }
            if (scanMode == ScanSettings.SCAN_MODE_OPPORTUNISTIC) {
                return "OPPORTUNISTIC";
            }
            return "MODE(" + scanMode + ")";
        }
    }

    /**
     * Pure policy function computing the effective scan mode & custom duty-cycle parameters.
     */
    static ScanPowerProfile computeScanPowerProfile(
            int requestedMode, boolean screenOn, boolean peerConnected, boolean inFastBurst) {
        if (requestedMode == ScanSettings.SCAN_MODE_OPPORTUNISTIC) {
            return new ScanPowerProfile(ScanSettings.SCAN_MODE_OPPORTUNISTIC, 0, 0);
        }
        if (requestedMode == ScanSettings.SCAN_MODE_LOW_LATENCY) {
            if (inFastBurst) {
                return new ScanPowerProfile(ScanSettings.SCAN_MODE_LOW_LATENCY, 0, 0);
            }
            if (peerConnected) {
                return new ScanPowerProfile(ScanSettings.SCAN_MODE_OPPORTUNISTIC, 0, 0);
            }
            return screenOn
                    ? new ScanPowerProfile(SEM_SCAN_MODE_CUSTOM, SCREEN_ON_IDLE_INTERVAL_MS, SCREEN_ON_IDLE_WINDOW_MS)
                    : new ScanPowerProfile(SEM_SCAN_MODE_CUSTOM, SCREEN_OFF_INTERVAL_MS, SCREEN_OFF_WINDOW_MS);
        }
        if (requestedMode == ScanSettings.SCAN_MODE_BALANCED
                || requestedMode == ScanSettings.SCAN_MODE_LOW_POWER
                || requestedMode == SCAN_MODE_AMBIENT_DISCOVERY) {
            if (peerConnected && !inFastBurst) {
                return new ScanPowerProfile(ScanSettings.SCAN_MODE_OPPORTUNISTIC, 0, 0);
            }
            if (!screenOn) {
                return new ScanPowerProfile(SEM_SCAN_MODE_CUSTOM, SCREEN_OFF_INTERVAL_MS, SCREEN_OFF_WINDOW_MS);
            }
            if (inFastBurst) {
                return new ScanPowerProfile(requestedMode, 0, 0);
            }
            return new ScanPowerProfile(SEM_SCAN_MODE_CUSTOM, SCREEN_ON_IDLE_INTERVAL_MS, SCREEN_ON_IDLE_WINDOW_MS);
        }
        return new ScanPowerProfile(requestedMode, 0, 0);
    }

    private final Object lock = new Object();
    private final IdentityHashMap<ScanCallback, Entry> entries = new IdentityHashMap<>();
    private final ArrayDeque<Long> realStartTimes = new ArrayDeque<>();
    private final Set<Long> connectedPeerIds = new HashSet<>();
    private final ThreadLocal<Boolean> bypass = new ThreadLocal<>();
    private final Handler handler;

    private boolean screenOn = true;
    private boolean receiversRegistered;
    private long fastBurstUntilMs;
    private boolean manualBurst;
    private Runnable burstExpiryTask;

    private static volatile boolean sSemScanInitAttempted;
    private static Constructor<ScanSettings.Builder> sBuilderCopyCtor;
    private static Method sSemSetCustomScanParams;

    BleScanThrottleGuard() {
        HandlerThread thread = new HandlerThread("TabS9BleScanGuard");
        thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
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

        installPeerConnectionTracker(module, loader);

        Log.i(TAG, "Installed adaptive BLE scan power optimizer & throttle guard (max "
                + MAX_STARTS_PER_WINDOW + " starts/" + WINDOW_MS + "ms, off="
                + SCREEN_OFF_WINDOW_MS + "ms/" + SCREEN_OFF_INTERVAL_MS + "ms, idle="
                + SCREEN_ON_IDLE_WINDOW_MS + "ms/" + SCREEN_ON_IDLE_INTERVAL_MS + "ms)");
    }

    private void installPeerConnectionTracker(LinkerCompat module, ClassLoader loader) {
        if (loader == null) return;
        try {
            Class<?> connNotifier = Class.forName("af.a", false, loader);
            Class<?> accessoryCls = Class.forName("ke.a", false, loader);
            Method notifyEvent = connNotifier.getDeclaredMethod("i", accessoryCls, int.class, int.class);
            Method getId = accessoryCls.getMethod("getId");

            module.hook(notifyEvent).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object accessory = chain.getArg(0);
                    int action = (Integer) chain.getArg(1);
                    if (accessory != null
                            && (action == ACTION_PEER_ATTACHED || action == ACTION_PEER_DETACHED)) {
                        long peerId = (Long) getId.invoke(accessory);
                        onPeerConnectionEvent(peerId, action == ACTION_PEER_ATTACHED);
                    }
                } catch (Throwable error) {
                    Log.w(TAG, "Peer connection state tracking error", error);
                }
                return result;
            });
            Log.i(TAG, "Installed AccessoryFramework peer connection tracker for BLE scan power saving");
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not install peer connection tracker for BLE power saving", error);
        }
    }

    private void ensureSystemReceiversLocked() {
        if (receiversRegistered) return;
        Context ctx = CompatSupport.currentApplication();
        if (ctx == null) return;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                screenOn = pm.isInteractive();
            }
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_ON.equals(action)) {
                        onScreenStateChanged(true);
                    } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        onScreenStateChanged(false);
                    } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                        int state = intent.getIntExtra(
                                BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                        if (state != BluetoothAdapter.STATE_ON) {
                            synchronized (lock) {
                                connectedPeerIds.clear();
                                resetAllLocked();
                            }
                        }
                    }
                }
            }, filter, Context.RECEIVER_EXPORTED);
            receiversRegistered = true;
        } catch (Throwable error) {
            Log.w(TAG, "Could not register BLE power optimizer screen/BT receiver", error);
        }
    }

    private void onScreenStateChanged(boolean interactive) {
        synchronized (lock) {
            if (screenOn == interactive) return;
            screenOn = interactive;
            long now = SystemClock.elapsedRealtime();
            if (interactive) {
                if (connectedPeerIds.isEmpty()) {
                    armFastBurstLocked(now, false);
                }
            } else {
                clearFastBurstLocked();
            }
            reapplyActiveScansLocked(interactive ? "screen_on" : "screen_off");
        }
    }

    private void onPeerConnectionEvent(long peerId, boolean attached) {
        synchronized (lock) {
            boolean wasConnected = !connectedPeerIds.isEmpty();
            if (attached) {
                connectedPeerIds.add(peerId);
            } else {
                connectedPeerIds.remove(peerId);
            }
            boolean isConnected = !connectedPeerIds.isEmpty();
            if (wasConnected == isConnected) return;
            if (isConnected) {
                if (!manualBurst) {
                    clearFastBurstLocked();
                }
                Log.i(TAG, "Peer connected (count=" + connectedPeerIds.size()
                        + "); downgrading background BLE scans to OPPORTUNISTIC");
            } else {
                if (screenOn) {
                    armFastBurstLocked(SystemClock.elapsedRealtime(), false);
                }
                Log.i(TAG, "All peers disconnected; restoring adaptive BLE discovery");
            }
            reapplyActiveScansLocked(isConnected ? "peer_connected" : "peer_disconnected");
        }
    }

    private void armFastBurstLocked(long nowMs, boolean isManual) {
        fastBurstUntilMs = nowMs + FAST_BURST_MS;
        if (isManual) {
            manualBurst = true;
        }
        if (burstExpiryTask != null) {
            handler.removeCallbacks(burstExpiryTask);
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    if (burstExpiryTask != this) return;
                    burstExpiryTask = null;
                    fastBurstUntilMs = 0L;
                    manualBurst = false;
                    reapplyActiveScansLocked("burst_expired");
                }
            }
        };
        burstExpiryTask = task;
        handler.postDelayed(task, FAST_BURST_MS);
    }

    private void clearFastBurstLocked() {
        fastBurstUntilMs = 0L;
        manualBurst = false;
        if (burstExpiryTask != null) {
            handler.removeCallbacks(burstExpiryTask);
            burstExpiryTask = null;
        }
    }

    private boolean isInFastBurstLocked(long nowMs) {
        return fastBurstUntilMs > nowMs;
    }

    private void reapplyActiveScansLocked(String reason) {
        if (!isBluetoothEnabled()) {
            resetAllLocked();
            return;
        }
        for (Entry entry : new ArrayList<>(entries.values())) {
            if (!entry.active && entry.pendingStart == null) continue;
            BluetoothLeScanner scanner = entry.pendingStart != null ? entry.pendingScanner : entry.scanner;
            List<ScanFilter> origFilters = entry.pendingStart != null ? entry.pendingFilters : entry.requestedFilters;
            ScanSettings origSettings = entry.pendingStart != null ? entry.pendingSettings : entry.requestedSettings;
            if (scanner == null || origSettings == null) continue;

            ScanPowerProfile targetProfile = computeProfileForLocked(origSettings);
            if (entry.pendingStart == null && entry.active
                    && Objects.equals(entry.effectiveProfile, targetProfile)) {
                continue;
            }
            scheduleOrStartLocked(entry, scanner, origFilters, origSettings, targetProfile, reason);
        }
    }

    private ScanPowerProfile computeProfileForLocked(ScanSettings requestedSettings) {
        int requestedMode = requestedSettings != null
                ? requestedSettings.getScanMode()
                : ScanSettings.SCAN_MODE_LOW_POWER;
        long now = SystemClock.elapsedRealtime();
        boolean inBurst = isInFastBurstLocked(now);
        boolean connected = !connectedPeerIds.isEmpty();
        return computeScanPowerProfile(requestedMode, screenOn, connected, inBurst);
    }

    private void handleStart(BluetoothLeScanner scanner, List<ScanFilter> filters,
            ScanSettings settings, ScanCallback callback) {
        synchronized (lock) {
            ensureSystemReceiversLocked();
            if (!isBluetoothEnabled()) {
                resetAllLocked();
                invokeRealStartLocked(null, scanner, filters, settings, null, settings, callback);
                return;
            }
            Entry entry = entries.get(callback);
            if (entry == null) {
                entry = new Entry(callback);
                entries.put(callback, entry);
            }

            long now = SystemClock.elapsedRealtime();
            int reqMode = settings != null ? settings.getScanMode() : ScanSettings.SCAN_MODE_LOW_POWER;
            if (reqMode == ScanSettings.SCAN_MODE_LOW_LATENCY) {
                armFastBurstLocked(now, true);
            } else if (reqMode == ScanSettings.SCAN_MODE_BALANCED
                    && screenOn && connectedPeerIds.isEmpty() && !isInFastBurstLocked(now)) {
                armFastBurstLocked(now, false);
            }

            ScanPowerProfile targetProfile = computeProfileForLocked(settings);

            if (entry.active && entry.scanner == scanner
                    && sameConfig(entry.requestedFilters, filters, entry.requestedSettings, settings)
                    && Objects.equals(entry.effectiveProfile, targetProfile)) {
                cancelPendingStartLocked(entry);
                cancelPendingStopLocked(entry);
                Log.i(TAG, "Coalesced redundant BLE scan restart (kept " + targetProfile + ")");
                return;
            }

            scheduleOrStartLocked(entry, scanner, filters, settings, targetProfile, "startScan");
        }
    }

    private void scheduleOrStartLocked(Entry entry, BluetoothLeScanner scanner,
            List<ScanFilter> requestedFilters, ScanSettings requestedSettings,
            ScanPowerProfile targetProfile, String reason) {
        cancelPendingStartLocked(entry);
        cancelPendingStopLocked(entry);

        ScanSettings effectiveSettings = buildEffectiveSettings(requestedSettings, targetProfile);
        long now = SystemClock.elapsedRealtime();
        long delayMs = computeDelayMsLocked(now);
        if (delayMs <= 0L) {
            if (entry.active) {
                invokeRealStopLocked(entry);
            }
            invokeRealStartLocked(entry, scanner, requestedFilters, requestedSettings,
                    targetProfile, effectiveSettings, entry.callback);
            logScanTransition(reason, requestedSettings, targetProfile);
            return;
        }

        // Defer start until a rolling-window slot opens. Keep any existing scan alive
        // until the new config actually takes over.
        final Entry target = entry;
        target.pendingScanner = scanner;
        target.pendingFilters = requestedFilters;
        target.pendingSettings = requestedSettings;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    if (target.pendingStart != this) return;
                    target.pendingStart = null;
                    BluetoothLeScanner s = target.pendingScanner;
                    List<ScanFilter> f = target.pendingFilters;
                    ScanSettings reqSt = target.pendingSettings;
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
                        target.pendingSettings = reqSt;
                        target.pendingStart = this;
                        handler.postDelayed(this, remaining);
                        return;
                    }
                    ScanPowerProfile latestProfile = computeProfileForLocked(reqSt);
                    if (target.active && target.scanner == s
                            && sameConfig(target.requestedFilters, f, target.requestedSettings, reqSt)
                            && Objects.equals(target.effectiveProfile, latestProfile)) {
                        return;
                    }
                    ScanSettings effSt = buildEffectiveSettings(reqSt, latestProfile);
                    if (target.active) {
                        invokeRealStopLocked(target);
                    }
                    invokeRealStartLocked(target, s, f, reqSt, latestProfile, effSt, target.callback);
                    logScanTransition("paced_" + reason, reqSt, latestProfile);
                }
            }
        };
        target.pendingStart = task;
        Log.i(TAG, "Pacing BLE startScan (" + reason + " -> " + targetProfile
                + ") by " + delayMs + "ms to avoid Android 5/30s scan throttle");
        handler.postDelayed(task, delayMs);
    }

    private static void logScanTransition(
            String reason, ScanSettings requested, ScanPowerProfile profile) {
        int reqMode = requested != null ? requested.getScanMode() : -99;
        if (profile != null && (profile.scanMode != reqMode || profile.isCustom())) {
            Log.i(TAG, "BLE scan optimized (" + reason + "): requested mode="
                    + reqMode + " -> " + profile);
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

    private static ScanSettings buildEffectiveSettings(
            ScanSettings original, ScanPowerProfile profile) {
        if (original == null || profile == null) return original;
        if (!profile.isCustom() && original.getScanMode() == profile.scanMode) {
            return original;
        }
        initSemScanReflection();
        try {
            ScanSettings.Builder builder;
            if (sBuilderCopyCtor != null) {
                builder = sBuilderCopyCtor.newInstance(original);
            } else {
                builder = new ScanSettings.Builder()
                        .setCallbackType(original.getCallbackType())
                        .setReportDelay(original.getReportDelayMillis())
                        .setLegacy(original.getLegacy())
                        .setPhy(original.getPhy());
            }
            if (profile.isCustom()) {
                if (sSemSetCustomScanParams != null) {
                    builder.setScanMode(SEM_SCAN_MODE_CUSTOM);
                    sSemSetCustomScanParams.invoke(
                            builder, profile.customIntervalMs, profile.customWindowMs);
                    return builder.build();
                }
                builder.setScanMode(ScanSettings.SCAN_MODE_LOW_POWER);
                return builder.build();
            }
            builder.setScanMode(profile.scanMode);
            return builder.build();
        } catch (Throwable error) {
            Log.w(TAG, "Failed to build optimized ScanSettings for " + profile
                    + ", falling back to original", error);
            return original;
        }
    }

    private static void initSemScanReflection() {
        if (sSemScanInitAttempted) return;
        sSemScanInitAttempted = true;
        try {
            sBuilderCopyCtor = ScanSettings.Builder.class.getConstructor(ScanSettings.class);
        } catch (Throwable ignored) {
        }
        try {
            sSemSetCustomScanParams = ScanSettings.Builder.class.getMethod(
                    "semSetCustomScanParams", int.class, int.class);
        } catch (Throwable ignored) {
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
            List<ScanFilter> requestedFilters, ScanSettings requestedSettings,
            ScanPowerProfile effectiveProfile, ScanSettings effectiveSettings,
            ScanCallback callback) {
        bypass.set(Boolean.TRUE);
        try {
            scanner.startScan(requestedFilters, effectiveSettings, callback);
            realStartTimes.addLast(SystemClock.elapsedRealtime());
            if (entry != null) {
                entry.scanner = scanner;
                entry.requestedFilters = requestedFilters;
                entry.requestedSettings = requestedSettings;
                entry.effectiveProfile = effectiveProfile;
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
        entry.requestedFilters = null;
        entry.requestedSettings = null;
        entry.effectiveProfile = null;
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
        clearFastBurstLocked();
        for (Entry entry : entries.values()) {
            cancelPendingStopLocked(entry);
            cancelPendingStartLocked(entry);
            entry.active = false;
            entry.requestedFilters = null;
            entry.requestedSettings = null;
            entry.effectiveProfile = null;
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
        List<ScanFilter> requestedFilters;
        ScanSettings requestedSettings;
        ScanPowerProfile effectiveProfile;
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

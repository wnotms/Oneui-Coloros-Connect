package local.tabs9.opluscompat;

import android.os.Bundle;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.SystemClock;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Binder transaction bridge installed inside com.oplus.dfs (hooked onto IDfsService$Stub.onTransact)
 * so DfsFtpServer in com.heytap.accessory can drive DFS client connect, full directory+file listing
 * (merging a7.e / FILEOP/listSubDirs directories with FILEOP/query2 MediaStore.Files entries),
 * direct w6.c stat/open/read2/create/write/release/mkdir/rmdir/unlink/rename, and zero-copy
 * ParcelFileDescriptor pipe streaming without requiring local /mnt/dfs FUSE or libjni_fuse_dfs.so.
 */
final class DfsBinderBridge {
    private static final String TAG = "TabS9Oplus";
    private static final int READ_CHUNK_SIZE = 1_048_576; // 1 MB P2P StreamTransfer reads
    private static final int WRITE_CHUNK_SIZE = 262_144;  // 256 KB write chunks
    private static final int CODE_MATCH_FILES = 1;        // MediaStore.Files.getContentUri("external")
    private static final int MTP_FORMAT_ASSOCIATION = 12289; // 0x3001 directory row in MediaStore.Files
    private static final int MSG_KEEP_ALIVE_ACTIVITY = 7;
    private static final long ACTIVITY_THROTTLE_MS = 3_000L;
    private static final long STAT_CACHE_TTL_MS = 30_000L;
    private static final int MAX_STAT_CACHE_SIZE = 8_192;

    private static final ExecutorService READ_STREAM_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "TabS9DfsReadPipe");
        t.setDaemon(true);
        return t;
    });

    private static final class CachedMeta {
        final String deviceId;
        final boolean isDir;
        final long size;
        final long mtimeSec;
        final long expiresAtMs;

        CachedMeta(String deviceId, boolean isDir, long size, long mtimeSec, long expiresAtMs) {
            this.deviceId = deviceId;
            this.isDir = isDir;
            this.size = size;
            this.mtimeSec = mtimeSec;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final class ReadChunk {
        final byte[] buf;
        final int length;
        final Throwable error;

        ReadChunk(byte[] buf, int length, Throwable error) {
            this.buf = buf;
            this.length = length;
            this.error = error;
        }
    }

    private final Method fuseGetInstance;
    private final Method fuseGetRemoteDeviceId;

    private final Method dentryMgrGet;
    private final Method dentryMgrGetDeviceCache;
    private final Method dentryCacheFindNode;
    private final Method dentryNodeChildren;
    private final Method dentryNodeName;
    private final Method dentryNodeStat;

    private final Method grpcMgrGet;
    private final Method grpcMgrGetClient;
    private final Method grpcQueryFiles;
    private final Method grpcStat;
    private final Method grpcOpen;
    private final Method grpcRead;
    private final Method grpcCreate;
    private final Method grpcWrite;
    private final Method grpcClose;
    private final Method grpcMkdir;
    private final Method grpcRmdir;
    private final Method grpcUnlink;
    private final Method grpcRename;

    private final Method globalMgrGet;
    private final Method globalMgrIsPtcRegistered;
    private final Method globalMgrIsP2pConnected;

    private final Method stateMachineGet;
    private final Method stateMachineSend;

    private final Method idfsRun;
    private final Method idfsLoadSubDirs;
    private final Field idfsLoadedDirsField;

    private final Object connectLock = new Object();
    private volatile long lastActivityTouchMs;
    private final LinkedHashMap<String, CachedMeta> metaCache =
            new LinkedHashMap<String, CachedMeta>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedMeta> eldest) {
                    return size() > MAX_STAT_CACHE_SIZE;
                }
            };

    private DfsBinderBridge(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> fuseCls = Class.forName("com.oplus.dfs.fuseFs.FuseFS", false, loader);
        this.fuseGetInstance = fuseCls.getDeclaredMethod("getInstance");
        this.fuseGetRemoteDeviceId = fuseCls.getDeclaredMethod("getRemoteDeviceID");

        Class<?> dentryMgrCls = Class.forName("a7.a", false, loader);
        this.dentryMgrGet = dentryMgrCls.getDeclaredMethod("e");
        this.dentryMgrGetDeviceCache = dentryMgrCls.getDeclaredMethod("d", String.class);

        Class<?> dentryCacheCls = Class.forName("a7.e", false, loader);
        this.dentryCacheFindNode = dentryCacheCls.getDeclaredMethod("z", String.class);

        Class<?> dentryNodeCls = Class.forName("a7.e$b", false, loader);
        this.dentryNodeChildren = dentryNodeCls.getDeclaredMethod("m");
        this.dentryNodeName = dentryNodeCls.getDeclaredMethod("t");
        this.dentryNodeStat = dentryNodeCls.getDeclaredMethod("v");

        Class<?> grpcMgrCls = Class.forName("w6.f", false, loader);
        this.grpcMgrGet = grpcMgrCls.getDeclaredMethod("d");
        this.grpcMgrGetClient = grpcMgrCls.getDeclaredMethod("e", String.class);

        Class<?> grpcClientCls = Class.forName("w6.c", false, loader);
        this.grpcQueryFiles = grpcClientCls.getDeclaredMethod("v", String.class);
        this.grpcStat = grpcClientCls.getDeclaredMethod("I", String.class);
        this.grpcOpen = grpcClientCls.getDeclaredMethod("t", String.class, int.class, int.class);
        this.grpcRead = grpcClientCls.getDeclaredMethod("y", int.class, byte[].class, int.class, long.class);
        this.grpcCreate = grpcClientCls.getDeclaredMethod(
                "h", String.class, int.class, int.class, String.class);
        this.grpcWrite = grpcClientCls.getDeclaredMethod(
                "M", int.class, byte[].class, int.class, long.class, String.class);
        this.grpcClose = grpcClientCls.getDeclaredMethod("g", int.class, String.class);
        this.grpcMkdir = grpcClientCls.getDeclaredMethod("s", String.class, int.class, String.class);
        this.grpcRmdir = grpcClientCls.getDeclaredMethod("C", String.class);
        this.grpcUnlink = grpcClientCls.getDeclaredMethod("K", String.class);
        this.grpcRename = grpcClientCls.getDeclaredMethod("B", String.class, String.class, int.class);

        Class<?> globalMgrCls = Class.forName("i7.a", false, loader);
        this.globalMgrGet = globalMgrCls.getDeclaredMethod("i");
        this.globalMgrIsPtcRegistered = globalMgrCls.getDeclaredMethod("D");
        this.globalMgrIsP2pConnected = globalMgrCls.getDeclaredMethod("l");

        Class<?> stateMachineCls = Class.forName("h7.q", false, loader);
        this.stateMachineGet = stateMachineCls.getDeclaredMethod("v");
        this.stateMachineSend = stateMachineCls.getDeclaredMethod("f0", int.class);

        Class<?> idfsImplCls = Class.forName("com.oplus.dfs.service.IDfsServiceImpl", false, loader);
        Class<?> callbackCls = Class.forName("com.oplus.dfs.IDfmServiceRemoteCallback", false, loader);
        this.idfsRun = idfsImplCls.getDeclaredMethod("L0", Bundle.class, callbackCls);
        this.idfsLoadSubDirs = idfsImplCls.getDeclaredMethod("D1", String.class, dentryCacheCls);
        this.idfsLoadSubDirs.setAccessible(true);
        this.idfsLoadedDirsField = idfsImplCls.getDeclaredField("b");
        this.idfsLoadedDirsField.setAccessible(true);
    }

    static void install(LinkerCompat module, ClassLoader loader) {
        try {
            DfsBinderBridge bridge = new DfsBinderBridge(loader);
            Class<?> stubCls = Class.forName("com.oplus.dfs.IDfsService$Stub", false, loader);
            Method onTransact = stubCls.getDeclaredMethod(
                    "onTransact", int.class, Parcel.class, Parcel.class, int.class);
            module.hook(onTransact).intercept(chain -> {
                int code = (Integer) chain.getArg(0);
                if (code < DfsFtpBridgeProtocol.TX_ENSURE_CONNECTED
                        || code > DfsFtpBridgeProtocol.TX_STATUS) {
                    return chain.proceed();
                }
                Object service = chain.getThisObject();
                Parcel data = (Parcel) chain.getArg(1);
                Parcel reply = (Parcel) chain.getArg(2);
                return bridge.handleTransaction(service, code, data, reply);
            });
            module.log(Log.INFO, TAG, "Installed DFS Binder FTP bridge in com.oplus.dfs");
        } catch (ReflectiveOperationException error) {
            module.log(Log.WARN, TAG, "Could not install DFS Binder FTP bridge", error);
        }
    }

    private void touchDfsActivity() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastActivityTouchMs < ACTIVITY_THROTTLE_MS) {
            return;
        }
        lastActivityTouchMs = now;
        try {
            Object sm = stateMachineGet.invoke(null);
            if (sm != null) {
                stateMachineSend.invoke(sm, MSG_KEEP_ALIVE_ACTIVITY);
            }
        } catch (Throwable ignored) {
        }
    }

    private CachedMeta getCachedMeta(String deviceId, String normPath) {
        long now = SystemClock.elapsedRealtime();
        synchronized (metaCache) {
            CachedMeta cached = metaCache.get(normPath);
            if (cached == null) {
                return null;
            }
            if (now >= cached.expiresAtMs || !deviceId.equals(cached.deviceId)) {
                metaCache.remove(normPath);
                return null;
            }
            return cached;
        }
    }

    private void putCachedMeta(String deviceId, String normPath, boolean isDir, long size, long mtimeSec) {
        long exp = SystemClock.elapsedRealtime() + STAT_CACHE_TTL_MS;
        synchronized (metaCache) {
            metaCache.put(normPath, new CachedMeta(deviceId, isDir, size, mtimeSec, exp));
        }
    }

    private void invalidateCachedMeta(String normPath) {
        if (normPath == null) return;
        synchronized (metaCache) {
            metaCache.remove(normPath);
            if (!"/".equals(normPath)) {
                String prefix = normPath + "/";
                metaCache.keySet().removeIf(k -> k.startsWith(prefix));
            }
        }
    }

    private boolean handleTransaction(Object idfsImpl, int code, Parcel data, Parcel reply) {
        data.enforceInterface(DfsFtpBridgeProtocol.INTERFACE_DESCRIPTOR);
        try {
            switch (code) {
                case DfsFtpBridgeProtocol.TX_ENSURE_CONNECTED: {
                    int timeoutMs = data.readInt();
                    int status = ensureConnected(idfsImpl, timeoutMs);
                    reply.writeNoException();
                    reply.writeInt(status);
                    return true;
                }
                case DfsFtpBridgeProtocol.TX_LIST_DIR: {
                    String relPath = data.readString();
                    handleListDir(idfsImpl, relPath, reply);
                    return true;
                }
                case DfsFtpBridgeProtocol.TX_STAT: {
                    String relPath = data.readString();
                    handleStat(relPath, reply);
                    return true;
                }
                case DfsFtpBridgeProtocol.TX_OPEN_READ_PIPE: {
                    String relPath = data.readString();
                    long offset = data.readLong();
                    handleOpenReadPipe(relPath, offset, reply);
                    return true;
                }
                case DfsFtpBridgeProtocol.TX_WRITE_FROM_PIPE: {
                    String relPath = data.readString();
                    ParcelFileDescriptor readEnd =
                            ParcelFileDescriptor.CREATOR.createFromParcel(data);
                    int status = handleWriteFromPipe(relPath, readEnd);
                    reply.writeNoException();
                    reply.writeInt(status);
                    return true;
                }
                case DfsFtpBridgeProtocol.TX_MKDIR: {
                    String relPath = data.readString();
                    int status = handleMkdir(relPath);
                    reply.writeNoException();
                    reply.writeInt(status);
                    return true;
                }
                case DfsFtpBridgeProtocol.TX_RMDIR: {
                    String relPath = data.readString();
                    int status = handleSimplePathRpc(relPath, grpcRmdir);
                    reply.writeNoException();
                    reply.writeInt(status);
                    return true;
                }
                case DfsFtpBridgeProtocol.TX_UNLINK: {
                    String relPath = data.readString();
                    int status = handleSimplePathRpc(relPath, grpcUnlink);
                    reply.writeNoException();
                    reply.writeInt(status);
                    return true;
                }
                case DfsFtpBridgeProtocol.TX_RENAME: {
                    String oldRel = data.readString();
                    String newRel = data.readString();
                    int status = handleRename(oldRel, newRel);
                    reply.writeNoException();
                    reply.writeInt(status);
                    return true;
                }
                case DfsFtpBridgeProtocol.TX_STATUS: {
                    String deviceId = getReadyDeviceId();
                    reply.writeNoException();
                    reply.writeInt(deviceId != null
                            ? DfsFtpBridgeProtocol.STATUS_OK
                            : DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED);
                    reply.writeString(deviceId != null ? deviceId : "");
                    return true;
                }
                default:
                    return false;
            }
        } catch (Throwable error) {
            Log.w(TAG, "DFS Binder FTP bridge tx=" + code + " failed", error);
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_IO_ERROR);
            return true;
        }
    }

    private String getReadyDeviceId() {
        try {
            Object fuse = fuseGetInstance.invoke(null);
            if (fuse == null) {
                return null;
            }
            String deviceId = (String) fuseGetRemoteDeviceId.invoke(fuse);
            if (deviceId == null || deviceId.isEmpty()) {
                return null;
            }
            Object dentryMgr = dentryMgrGet.invoke(null);
            Object cache = dentryMgr != null ? dentryMgrGetDeviceCache.invoke(dentryMgr, deviceId) : null;
            if (cache == null) {
                return null;
            }
            Object client = getGrpcClient(deviceId);
            if (client == null) {
                return null;
            }
            return deviceId;
        } catch (Throwable error) {
            return null;
        }
    }

    private Object getGrpcClient(String deviceId) throws Exception {
        Object grpcMgr = grpcMgrGet.invoke(null);
        return grpcMgr != null ? grpcMgrGetClient.invoke(grpcMgr, deviceId) : null;
    }

    private int ensureConnected(Object idfsImpl, int timeoutMs) {
        if (getReadyDeviceId() != null) {
            touchDfsActivity();
            return DfsFtpBridgeProtocol.STATUS_OK;
        }
        int clampedTimeout = Math.max(2_000, Math.min(timeoutMs, 30_000));
        synchronized (connectLock) {
            if (getReadyDeviceId() != null) {
                touchDfsActivity();
                return DfsFtpBridgeProtocol.STATUS_OK;
            }
            long startMs = SystemClock.elapsedRealtime();
            boolean forcedP2pSent = false;
            try {
                Object gm = globalMgrGet.invoke(null);
                boolean ptcReady = gm != null && Boolean.TRUE.equals(globalMgrIsPtcRegistered.invoke(gm));
                if (!ptcReady) {
                    Bundle initArgs = new Bundle();
                    initArgs.putInt("deviceType", 0);
                    initArgs.putString("deviceName", DfsFtpBridgeProtocol.AUTO_DEVICE_WILDCARD);
                    Log.i(TAG, "DFS FTP bridge: triggering IDfsServiceImpl.L0 auto-discovery");
                    idfsRun.invoke(idfsImpl, initArgs, null);
                }

                while (SystemClock.elapsedRealtime() - startMs < clampedTimeout) {
                    if (getReadyDeviceId() != null) {
                        touchDfsActivity();
                        Log.i(TAG, "DFS FTP bridge: remote phone ready in "
                                + (SystemClock.elapsedRealtime() - startMs) + "ms");
                        return DfsFtpBridgeProtocol.STATUS_OK;
                    }
                    long elapsed = SystemClock.elapsedRealtime() - startMs;
                    boolean p2pConnected = gm != null
                            && Boolean.TRUE.equals(globalMgrIsP2pConnected.invoke(gm));
                    boolean ptcNow = gm != null
                            && Boolean.TRUE.equals(globalMgrIsPtcRegistered.invoke(gm));
                    if (!forcedP2pSent && !p2pConnected && (ptcNow || elapsed >= 1500L)) {
                        forcedP2pSent = true;
                        Bundle p2pArgs = new Bundle();
                        p2pArgs.putBoolean("forcedP2PConnect", true);
                        Log.i(TAG, "DFS FTP bridge: triggering IDfsServiceImpl.L0 forcedP2PConnect");
                        idfsRun.invoke(idfsImpl, p2pArgs, null);
                    }
                    try {
                        Thread.sleep(150L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
                    }
                }
            } catch (Throwable error) {
                Log.w(TAG, "DFS FTP bridge: ensureConnected failed", error);
                return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
            }
            Log.w(TAG, "DFS FTP bridge: ensureConnected timed out after " + clampedTimeout + "ms");
            return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
        }
    }

    @SuppressWarnings("unchecked")
    private void handleListDir(Object idfsImpl, String relPath, Parcel reply) throws Exception {
        String deviceId = getReadyDeviceId();
        if (deviceId == null) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED);
            return;
        }
        touchDfsActivity();
        String norm = DfsFtpBridgeProtocol.normalizeFtpPath("/", relPath);
        String fusePath = DfsFtpBridgeProtocol.toFusePath(deviceId, norm);
        if (fusePath == null) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_INVALID_ARG);
            return;
        }
        Object dentryMgr = dentryMgrGet.invoke(null);
        Object cache = dentryMgrGetDeviceCache.invoke(dentryMgr, deviceId);
        Object client = getGrpcClient(deviceId);
        if (cache == null || client == null) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED);
            return;
        }

        // 1. Run FILEOP/listSubDirs (D1) and FILEOP/query2 (MediaStore.Files) concurrently to cut
        //    cold directory-open latency nearly in half.
        Future<Map<String, DfsFtpBridgeProtocol.DfsEntry>> filesFuture = READ_STREAM_POOL.submit(() -> {
            Map<String, DfsFtpBridgeProtocol.DfsEntry> remoteFiles = new LinkedHashMap<>();
            queryRemoteFilesIntoMap(client, norm, remoteFiles);
            return remoteFiles;
        });

        Set<String> loadedDirs = (Set<String>) idfsLoadedDirsField.get(null);
        if ("/".equals(norm)) {
            if (loadedDirs != null) {
                loadedDirs.add(fusePath);
            }
        } else {
            if (loadedDirs != null) {
                loadedDirs.add(fusePath);
            }
            try {
                idfsLoadSubDirs.invoke(idfsImpl, fusePath, cache);
            } catch (Throwable error) {
                Log.w(TAG, "DFS FTP bridge: D1 subdir refresh failed for " + fusePath, error);
            }
        }

        // Verify directory exists either in dentry cache or via remote statfs.
        Object dirNode = dentryCacheFindNode.invoke(cache, fusePath);
        if (dirNode == null && !"/".equals(norm)) {
            StructStat remoteDir = (StructStat) grpcStat.invoke(client, norm);
            if (remoteDir == null || !OsConstants.S_ISDIR(remoteDir.st_mode)) {
                filesFuture.cancel(true);
                reply.writeNoException();
                reply.writeInt(DfsFtpBridgeProtocol.STATUS_NOT_FOUND);
                return;
            }
        }

        Map<String, DfsFtpBridgeProtocol.DfsEntry> merged = new LinkedHashMap<>();

        // 2. Collect cached directory & file nodes from a7.e dentry tree.
        if (dirNode != null) {
            Map<?, ?> children = (Map<?, ?>) dentryNodeChildren.invoke(dirNode);
            if (children != null) {
                Collection<?> values = children.values();
                for (Object child : values) {
                    if (child == null) continue;
                    String name = (String) dentryNodeName.invoke(child);
                    if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)) {
                        continue;
                    }
                    StructStat st = (StructStat) dentryNodeStat.invoke(child);
                    boolean isDir = st != null && OsConstants.S_ISDIR(st.st_mode);
                    long size = (st != null && !isDir) ? Math.max(0L, st.st_size) : 0L;
                    long mtimeSec = st != null ? st.st_mtime : 0L;
                    merged.put(name, new DfsFtpBridgeProtocol.DfsEntry(name, isDir, size, mtimeSec));
                }
            }
        }

        // 3. Merge concurrent MediaStore.Files query2 results (preserving dirs from listSubDirs).
        try {
            Map<String, DfsFtpBridgeProtocol.DfsEntry> remoteFiles = filesFuture.get();
            if (remoteFiles != null) {
                for (Map.Entry<String, DfsFtpBridgeProtocol.DfsEntry> item : remoteFiles.entrySet()) {
                    DfsFtpBridgeProtocol.DfsEntry existing = merged.get(item.getKey());
                    if (existing != null && existing.isDir) {
                        continue;
                    }
                    merged.put(item.getKey(), item.getValue());
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "DFS FTP bridge: MediaStore query2 failed for " + norm, error);
        }

        List<DfsFtpBridgeProtocol.DfsEntry> entries = new ArrayList<>(merged.values());
        Collections.sort(entries, Comparator
                .comparing((DfsFtpBridgeProtocol.DfsEntry e) -> !e.isDir)
                .thenComparing(e -> e.name, String.CASE_INSENSITIVE_ORDER));

        String childPrefix = "/".equals(norm) ? "/" : (norm + "/");
        long metaExp = SystemClock.elapsedRealtime() + STAT_CACHE_TTL_MS;
        synchronized (metaCache) {
            for (DfsFtpBridgeProtocol.DfsEntry e : entries) {
                metaCache.put(childPrefix + e.name,
                        new CachedMeta(deviceId, e.isDir, e.size, e.mtimeSec, metaExp));
            }
        }

        reply.writeNoException();
        reply.writeInt(DfsFtpBridgeProtocol.STATUS_OK);
        reply.writeInt(entries.size());
        for (DfsFtpBridgeProtocol.DfsEntry e : entries) {
            reply.writeString(e.name);
            reply.writeInt(e.isDir ? 1 : 0);
            reply.writeLong(e.size);
            reply.writeLong(e.mtimeSec);
        }
    }

    private void queryRemoteFilesIntoMap(
            Object client, String normDir, Map<String, DfsFtpBridgeProtocol.DfsEntry> out)
            throws Exception {
        String relPrefix = DfsFtpBridgeProtocol.toMediaStoreRelativePath(normDir);
        JSONObject req = new JSONObject();
        req.put("mMatchCode", CODE_MATCH_FILES);
        JSONArray proj = new JSONArray();
        proj.put("_display_name");
        proj.put("_size");
        proj.put("date_modified");
        proj.put("format");
        proj.put("_data");
        req.put("projection", proj);
        if (relPrefix.isEmpty()) {
            req.put("selection", "(relative_path=? OR relative_path=?) AND format!=?");
            JSONArray selArgs = new JSONArray();
            selArgs.put("");
            selArgs.put("/");
            selArgs.put(String.valueOf(MTP_FORMAT_ASSOCIATION));
            req.put("selectionArgs", selArgs);
        } else {
            req.put("selection", "relative_path=? AND format!=?");
            JSONArray selArgs = new JSONArray();
            selArgs.put(relPrefix);
            selArgs.put(String.valueOf(MTP_FORMAT_ASSOCIATION));
            req.put("selectionArgs", selArgs);
        }
        req.put("sortOrder", "_display_name ASC");

        Object rawBatches = grpcQueryFiles.invoke(client, req.toString());
        if (!(rawBatches instanceof List<?>)) {
            return;
        }
        for (Object batchObj : (List<?>) rawBatches) {
            if (!(batchObj instanceof JSONArray)) {
                continue;
            }
            JSONArray batch = (JSONArray) batchObj;
            for (int i = 0; i < batch.length(); i++) {
                JSONObject row = batch.optJSONObject(i);
                if (row == null) continue;
                int format = parseIntSafe(row.optString("format", "0"), 0);
                if (format == MTP_FORMAT_ASSOCIATION) {
                    continue;
                }
                String name = row.optString("_display_name", "");
                if (name.isEmpty() || "null".equals(name)) {
                    String dataPath = row.optString("_data", "");
                    int slash = dataPath.lastIndexOf('/');
                    if (slash >= 0 && slash + 1 < dataPath.length()) {
                        name = dataPath.substring(slash + 1);
                    }
                }
                if (name.isEmpty() || ".".equals(name) || "..".equals(name) || name.indexOf('/') >= 0) {
                    continue;
                }
                // Keep directory entry if already present from listSubDirs.
                DfsFtpBridgeProtocol.DfsEntry existing = out.get(name);
                if (existing != null && existing.isDir) {
                    continue;
                }
                long size = parseLongSafe(row.optString("_size", "0"), 0L);
                long mtimeSec = parseLongSafe(row.optString("date_modified", "0"), 0L);
                out.put(name, new DfsFtpBridgeProtocol.DfsEntry(name, false, size, mtimeSec));
            }
        }
    }

    private static int parseIntSafe(String s, int def) {
        if (s == null || s.isEmpty() || "null".equals(s)) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static long parseLongSafe(String s, long def) {
        if (s == null || s.isEmpty() || "null".equals(s)) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private StructStat statRemote(String deviceId, String norm) throws Exception {
        String fusePath = DfsFtpBridgeProtocol.toFusePath(deviceId, norm);
        if (fusePath != null) {
            Object dentryMgr = dentryMgrGet.invoke(null);
            Object cache = dentryMgr != null ? dentryMgrGetDeviceCache.invoke(dentryMgr, deviceId) : null;
            Object node = cache != null ? dentryCacheFindNode.invoke(cache, fusePath) : null;
            if (node != null) {
                StructStat cached = (StructStat) dentryNodeStat.invoke(node);
                if (cached != null) {
                    return cached;
                }
            }
        }
        Object client = getGrpcClient(deviceId);
        return client != null ? (StructStat) grpcStat.invoke(client, norm) : null;
    }

    private void handleStat(String relPath, Parcel reply) throws Exception {
        String deviceId = getReadyDeviceId();
        if (deviceId == null) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED);
            return;
        }
        touchDfsActivity();
        String norm = DfsFtpBridgeProtocol.normalizeFtpPath("/", relPath);
        if (norm == null) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_INVALID_ARG);
            return;
        }
        if ("/".equals(norm)) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_OK);
            reply.writeInt(1);
            reply.writeLong(0L);
            reply.writeLong(System.currentTimeMillis() / 1000L);
            return;
        }
        CachedMeta cached = getCachedMeta(deviceId, norm);
        if (cached != null) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_OK);
            reply.writeInt(cached.isDir ? 1 : 0);
            reply.writeLong(cached.isDir ? 0L : Math.max(0L, cached.size));
            reply.writeLong(cached.mtimeSec);
            return;
        }
        StructStat st = statRemote(deviceId, norm);
        if (st == null) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_NOT_FOUND);
            return;
        }
        boolean isDir = OsConstants.S_ISDIR(st.st_mode);
        long size = isDir ? 0L : Math.max(0L, st.st_size);
        putCachedMeta(deviceId, norm, isDir, size, st.st_mtime);
        reply.writeNoException();
        reply.writeInt(DfsFtpBridgeProtocol.STATUS_OK);
        reply.writeInt(isDir ? 1 : 0);
        reply.writeLong(size);
        reply.writeLong(st.st_mtime);
    }

    private void handleOpenReadPipe(String relPath, long offset, Parcel reply) throws Exception {
        String deviceId = getReadyDeviceId();
        if (deviceId == null) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED);
            return;
        }
        touchDfsActivity();
        String norm = DfsFtpBridgeProtocol.normalizeFtpPath("/", relPath);
        if (norm == null || "/".equals(norm)) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_INVALID_ARG);
            return;
        }
        Object client = getGrpcClient(deviceId);
        if (client == null) {
            reply.writeNoException();
            reply.writeInt(DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED);
            return;
        }
        long resolvedSize = -1L;
        CachedMeta cached = getCachedMeta(deviceId, norm);
        if (cached != null) {
            if (cached.isDir) {
                reply.writeNoException();
                reply.writeInt(DfsFtpBridgeProtocol.STATUS_IS_DIR);
                return;
            }
            if (cached.size > 0L) {
                resolvedSize = cached.size;
            }
        }
        if (resolvedSize < 0L) {
            StructStat st = statRemote(deviceId, norm);
            if (st == null) {
                reply.writeNoException();
                reply.writeInt(DfsFtpBridgeProtocol.STATUS_NOT_FOUND);
                return;
            }
            if (OsConstants.S_ISDIR(st.st_mode)) {
                reply.writeNoException();
                reply.writeInt(DfsFtpBridgeProtocol.STATUS_IS_DIR);
                return;
            }
            resolvedSize = Math.max(0L, st.st_size);
            putCachedMeta(deviceId, norm, false, resolvedSize, st.st_mtime);
        }
        final long fileSize = resolvedSize;
        final long startPos = Math.max(0L, offset);
        final int fd = (Integer) grpcOpen.invoke(client, norm, OsConstants.O_RDONLY, 0666);
        if (fd < 0) {
            invalidateCachedMeta(norm);
            reply.writeNoException();
            reply.writeInt(fd);
            return;
        }

        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        ParcelFileDescriptor readEnd = pipe[0];
        ParcelFileDescriptor writeEnd = pipe[1];

        READ_STREAM_POOL.execute(() -> {
            Future<ReadChunk> nextFuture = null;
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                long remaining = fileSize - startPos;
                if (remaining > 0L) {
                    if (remaining <= READ_CHUNK_SIZE) {
                        // Single-chunk fast path (thumbnails, photos, docs): exact-sized buffer.
                        touchDfsActivity();
                        byte[] buf = new byte[(int) remaining];
                        long pos = startPos;
                        while (pos < fileSize) {
                            int want = (int) (fileSize - pos);
                            int n = (Integer) grpcRead.invoke(client, fd, buf, want, pos);
                            if (n <= 0) {
                                break;
                            }
                            out.write(buf, 0, n);
                            pos += n;
                        }
                    } else {
                        // 2-way read-ahead pipeline for multi-chunk files (large photos/videos):
                        // overlaps StreamTransfer handshake latency of chunk N+1 with writing chunk N.
                        long pos = startPos;
                        int firstWant = (int) Math.min(READ_CHUNK_SIZE, fileSize - pos);
                        Future<ReadChunk> currentFuture = submitReadChunk(client, fd, pos, firstWant);
                        long nextPos = pos + firstWant;
                        while (currentFuture != null) {
                            if (nextPos < fileSize) {
                                int nextWant = (int) Math.min(READ_CHUNK_SIZE, fileSize - nextPos);
                                nextFuture = submitReadChunk(client, fd, nextPos, nextWant);
                                nextPos += nextWant;
                            } else {
                                nextFuture = null;
                            }
                            ReadChunk chunk = currentFuture.get();
                            if (chunk.error != null) {
                                throw chunk.error;
                            }
                            if (chunk.length <= 0) {
                                break;
                            }
                            touchDfsActivity();
                            out.write(chunk.buf, 0, chunk.length);
                            if (chunk.length < chunk.buf.length) {
                                // Short read indicates EOF.
                                break;
                            }
                            currentFuture = nextFuture;
                            nextFuture = null;
                        }
                    }
                    out.flush();
                }
            } catch (Throwable error) {
                Log.w(TAG, "DFS FTP read pipe error for " + norm, error);
            } finally {
                if (nextFuture != null) {
                    nextFuture.cancel(true);
                }
                try {
                    grpcClose.invoke(client, fd, norm);
                } catch (Throwable ignored) {
                }
            }
        });

        reply.writeNoException();
        reply.writeInt(DfsFtpBridgeProtocol.STATUS_OK);
        reply.writeInt(1);
        readEnd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
        try {
            readEnd.close();
        } catch (IOException ignored) {
        }
    }

    private int handleWriteFromPipe(String relPath, ParcelFileDescriptor readEnd) {
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(readEnd)) {
            String deviceId = getReadyDeviceId();
            if (deviceId == null) {
                return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
            }
            touchDfsActivity();
            String norm = DfsFtpBridgeProtocol.normalizeFtpPath("/", relPath);
            if (norm == null || "/".equals(norm)) {
                return DfsFtpBridgeProtocol.STATUS_INVALID_ARG;
            }
            Object client = getGrpcClient(deviceId);
            if (client == null) {
                return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
            }
            StructStat existing = statRemote(deviceId, norm);
            if (existing != null) {
                if (OsConstants.S_ISDIR(existing.st_mode)) {
                    return DfsFtpBridgeProtocol.STATUS_IS_DIR;
                }
                int delRc = (Integer) grpcUnlink.invoke(client, norm);
                if (delRc < 0) {
                    Log.w(TAG, "DFS FTP write: unlink existing failed rc=" + delRc);
                }
            }
            int flags = OsConstants.O_CREAT | OsConstants.O_WRONLY | OsConstants.O_TRUNC;
            int fd = (Integer) grpcCreate.invoke(client, norm, flags, 0666, deviceId);
            if (fd < 0) {
                return fd;
            }
            try {
                byte[] buf = new byte[WRITE_CHUNK_SIZE];
                long pos = 0L;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) {
                        continue;
                    }
                    touchDfsActivity();
                    // w6.c.M serializes the entire byte[] via ByteString.copyFrom(buf), so trim
                    // short final chunks to prevent writing trailing zero garbage.
                    byte[] payload = (n == buf.length) ? buf : Arrays.copyOf(buf, n);
                    int written = (Integer) grpcWrite.invoke(client, fd, payload, n, pos, norm);
                    if (written < 0) {
                        return written;
                    }
                    pos += n;
                }
                return DfsFtpBridgeProtocol.STATUS_OK;
            } finally {
                invalidateCachedMeta(norm);
                try {
                    grpcClose.invoke(client, fd, norm);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "DFS FTP write pipe failed for " + relPath, error);
            return DfsFtpBridgeProtocol.STATUS_IO_ERROR;
        }
    }

    private int handleMkdir(String relPath) throws Exception {
        String deviceId = getReadyDeviceId();
        if (deviceId == null) {
            return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
        }
        touchDfsActivity();
        String norm = DfsFtpBridgeProtocol.normalizeFtpPath("/", relPath);
        if (norm == null || "/".equals(norm)) {
            return DfsFtpBridgeProtocol.STATUS_INVALID_ARG;
        }
        Object client = getGrpcClient(deviceId);
        if (client == null) {
            return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
        }
        int rc = (Integer) grpcMkdir.invoke(client, norm, 0755, deviceId);
        invalidateCachedMeta(norm);
        return rc >= 0 ? DfsFtpBridgeProtocol.STATUS_OK : rc;
    }

    private Future<ReadChunk> submitReadChunk(Object client, int fd, long pos, int want) {
        return READ_STREAM_POOL.submit(() -> {
            byte[] buf = new byte[want];
            try {
                int n = (Integer) grpcRead.invoke(client, fd, buf, want, pos);
                return new ReadChunk(buf, n, null);
            } catch (Throwable error) {
                return new ReadChunk(buf, -1, error);
            }
        });
    }

    private int handleSimplePathRpc(String relPath, Method rpc) throws Exception {
        String deviceId = getReadyDeviceId();
        if (deviceId == null) {
            return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
        }
        touchDfsActivity();
        String norm = DfsFtpBridgeProtocol.normalizeFtpPath("/", relPath);
        if (norm == null || "/".equals(norm)) {
            return DfsFtpBridgeProtocol.STATUS_INVALID_ARG;
        }
        Object client = getGrpcClient(deviceId);
        if (client == null) {
            return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
        }
        int rc = (Integer) rpc.invoke(client, norm);
        invalidateCachedMeta(norm);
        return rc >= 0 ? DfsFtpBridgeProtocol.STATUS_OK : rc;
    }

    private int handleRename(String oldRel, String newRel) throws Exception {
        String deviceId = getReadyDeviceId();
        if (deviceId == null) {
            return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
        }
        touchDfsActivity();
        String oldNorm = DfsFtpBridgeProtocol.normalizeFtpPath("/", oldRel);
        String newNorm = DfsFtpBridgeProtocol.normalizeFtpPath("/", newRel);
        if (oldNorm == null || newNorm == null || "/".equals(oldNorm) || "/".equals(newNorm)) {
            return DfsFtpBridgeProtocol.STATUS_INVALID_ARG;
        }
        Object client = getGrpcClient(deviceId);
        if (client == null) {
            return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
        }
        int rc = (Integer) grpcRename.invoke(client, oldNorm, newNorm, 0);
        invalidateCachedMeta(oldNorm);
        invalidateCachedMeta(newNorm);
        return rc >= 0 ? DfsFtpBridgeProtocol.STATUS_OK : rc;
    }
}

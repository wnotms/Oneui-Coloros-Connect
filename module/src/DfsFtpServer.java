package local.tabs9.opluscompat;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local loopback-only (127.0.0.1:2121) RFC-959 + RFC-3659 + RFC-2640 FTP server hosted in
 * com.heytap.accessory so Samsung One UI My Files ("Network storage -> FTP server") can browse,
 * preview, copy, upload, rename, and delete files on the paired ColorOS/OnePlus phone over
 * OPPO's native DFS + Wi-Fi Direct channel.
 *
 * Power model:
 * - Idle: a single daemon thread blocked inside ServerSocket.accept() on 127.0.0.1:2121
 *   (0% CPU, 0 wakeups, 0 mAh). com.oplus.dfs is NOT bound or running.
 * - Active: binds com.oplus.dfs/.service.DfsService on demand when My Files connects.
 * - Teardown: unbinds DfsService 45s after the last FTP session closes so com.oplus.dfs
 *   tears down Wi-Fi P2P and exits back to 0 mAh standby.
 */
final class DfsFtpServer implements Closeable {
    private static final String TAG = "TabS9Oplus";
    private static final int CONNECT_TIMEOUT_MS = 18_000;
    private static final int BIND_TIMEOUT_MS = 8_000;
    private static final int CONTROL_SO_TIMEOUT_MS = 300_000; // 5 min idle session timeout
    private static final int DATA_ACCEPT_TIMEOUT_MS = 30_000;
    private static final int IO_BUFFER_SIZE = 262_144; // 256 KB loopback streaming chunks
    static final long IDLE_UNBIND_DELAY_MS = 45_000L;
    static final long DIR_CACHE_TTL_MS = 3_000L;
    static final long ENTRY_CACHE_TTL_MS = 30_000L;
    static final long READY_CACHE_TTL_MS = 3_000L;
    static final int MAX_DIR_CACHE_SIZE = 64;
    static final int MAX_ENTRY_CACHE_SIZE = 8_192;

    private static final Object SINGLETON_LOCK = new Object();
    private static DfsFtpServer sInstance;
    private static boolean sPrefObserverRegistered;

    interface FtpBackend {
        void onSessionOpened();
        void onSessionClosed();
        default void onServerStopped() {}
        int ensureConnected(int timeoutMs);
        List<DfsFtpBridgeProtocol.DfsEntry> listDir(String normalizedPath);
        DfsFtpBridgeProtocol.DfsEntry stat(String normalizedPath);
        InputStream openRead(String normalizedPath, long offset) throws IOException;
        int writeFile(String normalizedPath, InputStream data) throws IOException;
        int mkdir(String normalizedPath);
        int rmdir(String normalizedPath);
        int delete(String normalizedPath);
        int rename(String oldNormalizedPath, String newNormalizedPath);
    }

    private final FtpBackend backend;
    private final int requestedPort;
    private final ServerSocket serverSocket;
    private final ExecutorService sessionPool;
    private final Set<Socket> activeControlSockets = ConcurrentHashMap.newKeySet();
    private final Thread acceptThread;
    private volatile boolean stopped;

    static void initPreferenceObserver(Context context) {
        if (context == null) {
            startIfNeeded();
            return;
        }
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        synchronized (SINGLETON_LOCK) {
            if (!sPrefObserverRegistered) {
                sPrefObserverRegistered = true;
                try {
                    appCtx.getContentResolver().registerContentObserver(
                            CompatPrefs.SETTINGS_URI.buildUpon()
                                    .appendPath("global")
                                    .appendPath(CompatPrefs.KEY_DFS_FTP_ENABLED)
                                    .build(),
                            false,
                            new ContentObserver(new Handler(Looper.getMainLooper())) {
                                @Override
                                public void onChange(boolean selfChange) {
                                    syncWithPreference(appCtx);
                                }
                            });
                } catch (Throwable error) {
                    sPrefObserverRegistered = false;
                    Log.w(TAG, "Could not register DFS FTP preference observer", error);
                }
            }
        }
        syncWithPreference(appCtx);
    }

    static void syncWithPreference(Context context) {
        boolean enabled = CompatPrefs.isDfsFtpEnabled(context);
        if (enabled) {
            startIfNeeded();
        } else {
            stopIfRunning("disabled in WebUI");
        }
    }

    static void startIfNeeded() {
        synchronized (SINGLETON_LOCK) {
            if (sInstance != null && !sInstance.stopped) {
                return;
            }
            try {
                sInstance = new DfsFtpServer(
                        DfsFtpBridgeProtocol.DEFAULT_FTP_PORT, new BinderDfsBackend());
                Log.i(TAG, "DFS loopback FTP server listening on "
                        + DfsFtpBridgeProtocol.LOOPBACK_HOST + ":" + sInstance.getLocalPort());
            } catch (IOException error) {
                Log.w(TAG, "Failed to start DFS loopback FTP server on port "
                        + DfsFtpBridgeProtocol.DEFAULT_FTP_PORT, error);
            }
        }
    }

    static void stopIfRunning(String reason) {
        DfsFtpServer running;
        synchronized (SINGLETON_LOCK) {
            running = sInstance;
            sInstance = null;
        }
        if (running != null) {
            running.close();
            Log.i(TAG, "DFS loopback FTP server stopped (" + reason + ")");
        }
    }

    DfsFtpServer(int port, FtpBackend backend) throws IOException {
        this.backend = backend;
        this.requestedPort = port;
        InetAddress loopback = InetAddress.getByName(DfsFtpBridgeProtocol.LOOPBACK_HOST);
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new java.net.InetSocketAddress(loopback, port), 16);
        this.serverSocket = ss;
        this.sessionPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "TabS9DfsFtpSession");
            t.setDaemon(true);
            return t;
        });
        this.acceptThread = new Thread(this::acceptLoop, "TabS9DfsFtpAccept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    int getLocalPort() {
        return serverSocket.getLocalPort();
    }

    int getRequestedPort() {
        return requestedPort;
    }

    private void acceptLoop() {
        while (!stopped) {
            try {
                Socket client = serverSocket.accept();
                if (stopped) {
                    closeQuietly(client);
                    break;
                }
                sessionPool.execute(() -> handleClient(client));
            } catch (IOException error) {
                if (!stopped) {
                    Log.w(TAG, "DFS FTP accept error", error);
                }
            }
        }
    }

    @Override
    public void close() {
        stopped = true;
        closeQuietly(serverSocket);
        for (Socket sock : activeControlSockets) {
            closeQuietly(sock);
        }
        activeControlSockets.clear();
        sessionPool.shutdownNow();
        backend.onServerStopped();
    }

    private void handleClient(Socket controlSocket) {
        activeControlSockets.add(controlSocket);
        backend.onSessionOpened();
        ServerSocket passiveSocket = null;
        try {
            controlSocket.setSoTimeout(CONTROL_SO_TIMEOUT_MS);
            controlSocket.setTcpNoDelay(true);
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(controlSocket.getInputStream(), StandardCharsets.UTF_8));
            BufferedOutputStream out = new BufferedOutputStream(controlSocket.getOutputStream());

            sendLine(out, "220 TabS9 OneUI-ColorOS DFS FTP Bridge ready");

            String cwd = "/";
            long restOffset = 0L;
            String renameFrom = null;
            boolean loggedIn = false;

            String line;
            while (!stopped && (line = in.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                int sp = line.indexOf(' ');
                String cmd = (sp < 0 ? line : line.substring(0, sp)).toUpperCase(Locale.US);
                String arg = (sp < 0 ? "" : line.substring(sp + 1));

                switch (cmd) {
                    case "USER":
                        loggedIn = true;
                        sendLine(out, "331 User accepted, password optional");
                        break;
                    case "PASS":
                        loggedIn = true;
                        sendLine(out, "230 Logged in");
                        break;
                    case "SYST":
                        sendLine(out, "215 UNIX Type: L8");
                        break;
                    case "FEAT":
                        sendRaw(out, "211-Features:\r\n"
                                + " UTF8\r\n"
                                + " SIZE\r\n"
                                + " MDTM\r\n"
                                + " REST STREAM\r\n"
                                + " MLST type*;size*;modify*;\r\n"
                                + " MLSD\r\n"
                                + " EPSV\r\n"
                                + " PASV\r\n"
                                + " TVFS\r\n"
                                + "211 End\r\n");
                        break;
                    case "OPTS":
                        if (arg.toUpperCase(Locale.US).startsWith("UTF8")) {
                            sendLine(out, "200 UTF8 mode enabled");
                        } else {
                            sendLine(out, "200 OK");
                        }
                        break;
                    case "TYPE":
                        sendLine(out, "200 Type set to " + (arg.isEmpty() ? "I" : arg));
                        break;
                    case "MODE":
                    case "STRU":
                    case "NOOP":
                    case "ALLO":
                        sendLine(out, "200 OK");
                        break;
                    case "PWD":
                    case "XPWD":
                        sendLine(out, "257 \"" + cwd.replace("\"", "\"\"") + "\" is current directory");
                        break;
                    case "QUIT":
                        sendLine(out, "221 Goodbye");
                        return;
                    case "ABOR":
                        closeQuietly(passiveSocket);
                        passiveSocket = null;
                        sendLine(out, "226 Abort complete");
                        break;
                    case "PASV":
                    case "EPSV":
                        closeQuietly(passiveSocket);
                        passiveSocket = openPassiveSocket();
                        if (passiveSocket == null) {
                            sendLine(out, "425 Cannot open passive connection");
                        } else if ("EPSV".equals(cmd)) {
                            sendLine(out, DfsFtpBridgeProtocol.formatEpsvReply(
                                    passiveSocket.getLocalPort()));
                        } else {
                            sendLine(out, DfsFtpBridgeProtocol.formatPasvReply(
                                    passiveSocket.getLocalPort()));
                        }
                        break;
                    case "REST":
                        try {
                            long parsed = Long.parseLong(arg.trim());
                            if (parsed < 0L) {
                                sendLine(out, "501 Invalid REST offset");
                            } else {
                                restOffset = parsed;
                                sendLine(out, "350 Restarting at " + restOffset);
                            }
                        } catch (NumberFormatException bad) {
                            sendLine(out, "501 Invalid REST offset");
                        }
                        break;
                    case "CWD":
                    case "XCWD": {
                        if (!ensureReady(out, loggedIn)) break;
                        String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                        if (target == null) {
                            sendLine(out, "550 Invalid path");
                            break;
                        }
                        if ("/".equals(target)) {
                            cwd = "/";
                            sendLine(out, "250 Directory changed to /");
                            break;
                        }
                        DfsFtpBridgeProtocol.DfsEntry st = backend.stat(target);
                        if (st != null && st.isDir) {
                            cwd = target;
                            sendLine(out, "250 Directory changed to " + cwd);
                        } else {
                            sendLine(out, "550 Not a directory: " + target);
                        }
                        break;
                    }
                    case "CDUP":
                    case "XCUP":
                        cwd = DfsFtpBridgeProtocol.parentPath(cwd);
                        sendLine(out, "250 Directory changed to " + cwd);
                        break;
                    case "SIZE": {
                        if (!ensureReady(out, loggedIn)) break;
                        String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                        if (target == null) {
                            sendLine(out, "550 Invalid path");
                            break;
                        }
                        DfsFtpBridgeProtocol.DfsEntry st = backend.stat(target);
                        if (st == null || st.isDir) {
                            sendLine(out, "550 Not a plain file");
                        } else {
                            sendLine(out, "213 " + st.size);
                        }
                        break;
                    }
                    case "MDTM": {
                        if (!ensureReady(out, loggedIn)) break;
                        String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                        if (target == null) {
                            sendLine(out, "550 Invalid path");
                            break;
                        }
                        DfsFtpBridgeProtocol.DfsEntry st = backend.stat(target);
                        if (st == null) {
                            sendLine(out, "550 File not found");
                        } else {
                            sendLine(out, "213 " + DfsFtpBridgeProtocol.formatMdtm(st.mtimeSec));
                        }
                        break;
                    }
                    case "MLST": {
                        if (!ensureReady(out, loggedIn)) break;
                        String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                        if (target == null) {
                            sendLine(out, "550 Invalid path");
                            break;
                        }
                        DfsFtpBridgeProtocol.DfsEntry st = "/".equals(target)
                                ? new DfsFtpBridgeProtocol.DfsEntry("", true, 0L, System.currentTimeMillis() / 1000L)
                                : backend.stat(target);
                        if (st == null) {
                            sendLine(out, "550 File not found");
                        } else {
                            sendRaw(out, "250-Listing " + target + "\r\n"
                                    + DfsFtpBridgeProtocol.formatMlstFacts(st, target) + "\r\n"
                                    + "250 End\r\n");
                        }
                        break;
                    }
                    case "MLSD":
                    case "LIST":
                    case "NLST": {
                        ServerSocket dataListener = passiveSocket;
                        passiveSocket = null;
                        if (dataListener == null) {
                            sendLine(out, "425 Use PASV or EPSV first");
                            break;
                        }
                        try {
                            if (!ensureReady(out, loggedIn)) break;
                            String cleanArg = DfsFtpBridgeProtocol.stripListOptions(arg);
                            String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, cleanArg);
                            if (target == null) {
                                sendLine(out, "550 Invalid path");
                                break;
                            }
                            List<DfsFtpBridgeProtocol.DfsEntry> entries = backend.listDir(target);
                            if (entries == null) {
                                DfsFtpBridgeProtocol.DfsEntry single = backend.stat(target);
                                if (single != null && !single.isDir) {
                                    entries = Collections.singletonList(single);
                                } else {
                                    sendLine(out, "550 Directory not found: " + target);
                                    break;
                                }
                            }
                            sendLine(out, "150 Opening data connection for " + cmd);
                            try (Socket dataSocket = dataListener.accept()) {
                                configureDataSocket(dataSocket, DATA_ACCEPT_TIMEOUT_MS);
                                OutputStream dataOut = new BufferedOutputStream(
                                        dataSocket.getOutputStream(), IO_BUFFER_SIZE);
                                long nowMs = System.currentTimeMillis();
                                for (DfsFtpBridgeProtocol.DfsEntry e : entries) {
                                    String row;
                                    if ("MLSD".equals(cmd)) {
                                        row = DfsFtpBridgeProtocol.formatMlsdLine(e);
                                    } else if ("LIST".equals(cmd)) {
                                        row = DfsFtpBridgeProtocol.formatListLine(e, nowMs);
                                    } else {
                                        row = DfsFtpBridgeProtocol.sanitizeDisplayName(e.name) + "\r\n";
                                    }
                                    dataOut.write(row.getBytes(StandardCharsets.UTF_8));
                                }
                                dataOut.flush();
                            }
                            sendLine(out, "226 Transfer complete");
                        } catch (IOException ioe) {
                            sendLine(out, "426 Data connection failed");
                        } finally {
                            closeQuietly(dataListener);
                        }
                        break;
                    }
                    case "RETR": {
                        long offset = restOffset;
                        restOffset = 0L;
                        ServerSocket dataListener = passiveSocket;
                        passiveSocket = null;
                        if (dataListener == null) {
                            sendLine(out, "425 Use PASV or EPSV first");
                            break;
                        }
                        try {
                            if (!ensureReady(out, loggedIn)) break;
                            String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                            if (target == null || "/".equals(target)) {
                                sendLine(out, "550 Invalid file path");
                                break;
                            }
                            try (InputStream fileIn = backend.openRead(target, offset)) {
                                if (fileIn == null) {
                                    sendLine(out, "550 Cannot open file: " + target);
                                    break;
                                }
                                sendLine(out, "150 Opening binary data connection for " + target);
                                try (Socket dataSocket = dataListener.accept()) {
                                    configureDataSocket(dataSocket, 60_000);
                                    OutputStream dataOut = new BufferedOutputStream(
                                            dataSocket.getOutputStream(), IO_BUFFER_SIZE);
                                    byte[] buf = new byte[IO_BUFFER_SIZE];
                                    int n;
                                    while ((n = fileIn.read(buf)) >= 0) {
                                        if (n > 0) {
                                            dataOut.write(buf, 0, n);
                                        }
                                    }
                                    dataOut.flush();
                                }
                                sendLine(out, "226 Transfer complete");
                            }
                        } catch (IOException ioe) {
                            sendLine(out, "426 Transfer aborted");
                        } finally {
                            closeQuietly(dataListener);
                        }
                        break;
                    }
                    case "STOR": {
                        restOffset = 0L;
                        ServerSocket dataListener = passiveSocket;
                        passiveSocket = null;
                        if (dataListener == null) {
                            sendLine(out, "425 Use PASV or EPSV first");
                            break;
                        }
                        try {
                            if (!ensureReady(out, loggedIn)) break;
                            String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                            if (target == null || "/".equals(target)) {
                                sendLine(out, "550 Invalid target path");
                                break;
                            }
                            sendLine(out, "150 Ok to send data");
                            int status;
                            try (Socket dataSocket = dataListener.accept();
                                 InputStream dataIn = new BufferedInputStream(
                                         dataSocket.getInputStream(), IO_BUFFER_SIZE)) {
                                configureDataSocket(dataSocket, 60_000);
                                status = backend.writeFile(target, dataIn);
                            }
                            if (status == DfsFtpBridgeProtocol.STATUS_OK) {
                                sendLine(out, "226 Transfer complete");
                            } else {
                                sendLine(out, "550 Write failed (code=" + status + ")");
                            }
                        } catch (IOException ioe) {
                            sendLine(out, "426 Data transfer error");
                        } finally {
                            closeQuietly(dataListener);
                        }
                        break;
                    }
                    case "MKD":
                    case "XMKD": {
                        if (!ensureReady(out, loggedIn)) break;
                        String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                        if (target == null || "/".equals(target)) {
                            sendLine(out, "550 Invalid directory path");
                            break;
                        }
                        int rc = backend.mkdir(target);
                        if (rc == DfsFtpBridgeProtocol.STATUS_OK) {
                            sendLine(out, "257 \"" + target.replace("\"", "\"\"") + "\" created");
                        } else {
                            sendLine(out, "550 MKD failed (code=" + rc + ")");
                        }
                        break;
                    }
                    case "RMD":
                    case "XRMD": {
                        if (!ensureReady(out, loggedIn)) break;
                        String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                        if (target == null || "/".equals(target)) {
                            sendLine(out, "550 Invalid directory path");
                            break;
                        }
                        int rc = backend.rmdir(target);
                        if (rc == DfsFtpBridgeProtocol.STATUS_OK) {
                            sendLine(out, "250 Directory removed");
                        } else {
                            sendLine(out, "550 RMD failed (code=" + rc + ")");
                        }
                        break;
                    }
                    case "DELE": {
                        if (!ensureReady(out, loggedIn)) break;
                        String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                        if (target == null || "/".equals(target)) {
                            sendLine(out, "550 Invalid file path");
                            break;
                        }
                        int rc = backend.delete(target);
                        if (rc == DfsFtpBridgeProtocol.STATUS_OK) {
                            sendLine(out, "250 File deleted");
                        } else {
                            sendLine(out, "550 DELE failed (code=" + rc + ")");
                        }
                        break;
                    }
                    case "RNFR": {
                        if (!ensureReady(out, loggedIn)) break;
                        String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                        if (target == null || "/".equals(target) || backend.stat(target) == null) {
                            renameFrom = null;
                            sendLine(out, "550 Source not found");
                        } else {
                            renameFrom = target;
                            sendLine(out, "350 Ready for RNTO");
                        }
                        break;
                    }
                    case "RNTO": {
                        String from = renameFrom;
                        renameFrom = null;
                        if (from == null) {
                            sendLine(out, "503 Bad sequence of commands (RNFR required)");
                            break;
                        }
                        if (!ensureReady(out, loggedIn)) break;
                        String target = DfsFtpBridgeProtocol.normalizeFtpPath(cwd, arg);
                        if (target == null || "/".equals(target)) {
                            sendLine(out, "550 Invalid destination path");
                            break;
                        }
                        int rc = backend.rename(from, target);
                        if (rc == DfsFtpBridgeProtocol.STATUS_OK) {
                            sendLine(out, "250 Rename successful");
                        } else {
                            sendLine(out, "550 Rename failed (code=" + rc + ")");
                        }
                        break;
                    }
                    default:
                        sendLine(out, "502 Command not implemented: " + cmd);
                        break;
                }
            }
        } catch (SocketTimeoutException timeout) {
            // Idle control socket timed out cleanly
        } catch (IOException ignored) {
            // Client closed connection
        } finally {
            activeControlSockets.remove(controlSocket);
            closeQuietly(passiveSocket);
            closeQuietly(controlSocket);
            backend.onSessionClosed();
        }
    }

    private boolean ensureReady(OutputStream out, boolean loggedIn) throws IOException {
        if (!loggedIn) {
            sendLine(out, "530 Please login with USER and PASS");
            return false;
        }
        int rc = backend.ensureConnected(CONNECT_TIMEOUT_MS);
        if (rc != DfsFtpBridgeProtocol.STATUS_OK) {
            sendLine(out, "421 Phone DFS unavailable (code=" + rc
                    + "); keep phone Bluetooth/Wi-Fi enabled");
            return false;
        }
        return true;
    }

    private static ServerSocket openPassiveSocket() {
        try {
            InetAddress loopback = InetAddress.getByName(DfsFtpBridgeProtocol.LOOPBACK_HOST);
            ServerSocket data = new ServerSocket();
            data.bind(new java.net.InetSocketAddress(loopback, 0), 2);
            data.setSoTimeout(DATA_ACCEPT_TIMEOUT_MS);
            return data;
        } catch (IOException error) {
            return null;
        }
    }

    private static void sendLine(OutputStream out, String line) throws IOException {
        sendRaw(out, line + "\r\n");
    }

    private static void sendRaw(OutputStream out, String payload) throws IOException {
        out.write(payload.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void configureDataSocket(Socket socket, int timeoutMs) {
        try {
            socket.setSoTimeout(timeoutMs);
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(IO_BUFFER_SIZE);
            socket.setReceiveBufferSize(IO_BUFFER_SIZE);
        } catch (IOException ignored) {
        }
    }

    /**
     * Bounded short-TTL metadata cache that eliminates Samsung My Files' N+1 MDTM/SIZE/CWD
     * remote statfs storm (hundreds of sequential gRPC calls per folder) and duplicate LIST calls.
     */
    static final class MetadataCache {
        private static final class CachedDir {
            final List<DfsFtpBridgeProtocol.DfsEntry> entries;
            final long expiresAtMs;

            CachedDir(List<DfsFtpBridgeProtocol.DfsEntry> entries, long expiresAtMs) {
                this.entries = entries;
                this.expiresAtMs = expiresAtMs;
            }
        }

        private static final class CachedEntry {
            final DfsFtpBridgeProtocol.DfsEntry entry;
            final long expiresAtMs;

            CachedEntry(DfsFtpBridgeProtocol.DfsEntry entry, long expiresAtMs) {
                this.entry = entry;
                this.expiresAtMs = expiresAtMs;
            }
        }

        private final long dirTtlMs;
        private final long entryTtlMs;
        private final int maxDirs;
        private final int maxEntries;
        private final LinkedHashMap<String, CachedDir> dirCache;
        private final LinkedHashMap<String, CachedEntry> entryCache;

        MetadataCache() {
            this(DIR_CACHE_TTL_MS, ENTRY_CACHE_TTL_MS, MAX_DIR_CACHE_SIZE, MAX_ENTRY_CACHE_SIZE);
        }

        MetadataCache(long dirTtlMs, long entryTtlMs, int maxDirs, int maxEntries) {
            this.dirTtlMs = dirTtlMs;
            this.entryTtlMs = entryTtlMs;
            this.maxDirs = Math.max(1, maxDirs);
            this.maxEntries = Math.max(1, maxEntries);
            this.dirCache = new LinkedHashMap<String, CachedDir>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedDir> eldest) {
                    return size() > MetadataCache.this.maxDirs;
                }
            };
            this.entryCache = new LinkedHashMap<String, CachedEntry>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedEntry> eldest) {
                    return size() > MetadataCache.this.maxEntries;
                }
            };
        }

        synchronized List<DfsFtpBridgeProtocol.DfsEntry> getDir(String normalizedDir, long nowMs) {
            CachedDir cached = dirCache.get(normalizedDir);
            if (cached == null) {
                return null;
            }
            if (nowMs >= cached.expiresAtMs) {
                dirCache.remove(normalizedDir);
                return null;
            }
            return cached.entries;
        }

        synchronized void putDir(String normalizedDir, List<DfsFtpBridgeProtocol.DfsEntry> entries, long nowMs) {
            if (normalizedDir == null || entries == null) {
                return;
            }
            List<DfsFtpBridgeProtocol.DfsEntry> snapshot =
                    Collections.unmodifiableList(new ArrayList<>(entries));
            dirCache.put(normalizedDir, new CachedDir(snapshot, nowMs + dirTtlMs));
            long entryExp = nowMs + entryTtlMs;
            String prefix = "/".equals(normalizedDir) ? "/" : (normalizedDir + "/");
            for (DfsFtpBridgeProtocol.DfsEntry e : snapshot) {
                if (e != null && e.name != null && !e.name.isEmpty()) {
                    entryCache.put(prefix + e.name, new CachedEntry(e, entryExp));
                }
            }
        }

        synchronized DfsFtpBridgeProtocol.DfsEntry getEntry(String normalizedPath, long nowMs) {
            CachedEntry cached = entryCache.get(normalizedPath);
            if (cached == null) {
                return null;
            }
            if (nowMs >= cached.expiresAtMs) {
                entryCache.remove(normalizedPath);
                return null;
            }
            return cached.entry;
        }

        synchronized void putEntry(String normalizedPath, DfsFtpBridgeProtocol.DfsEntry entry, long nowMs) {
            if (normalizedPath == null || entry == null) {
                return;
            }
            entryCache.put(normalizedPath, new CachedEntry(entry, nowMs + entryTtlMs));
        }

        synchronized void invalidatePathAndParent(String normalizedPath) {
            if (normalizedPath == null) {
                return;
            }
            entryCache.remove(normalizedPath);
            dirCache.remove(normalizedPath);
            String parent = DfsFtpBridgeProtocol.parentPath(normalizedPath);
            dirCache.remove(parent);
            if (!"/".equals(normalizedPath)) {
                String prefix = normalizedPath + "/";
                dirCache.keySet().removeIf(k -> k.startsWith(prefix));
                entryCache.keySet().removeIf(k -> k.startsWith(prefix));
            }
        }

        synchronized void clear() {
            dirCache.clear();
            entryCache.clear();
        }

        synchronized int entryCount() {
            return entryCache.size();
        }
    }

    /**
     * Production backend running in com.heytap.accessory that binds com.oplus.dfs/.service.DfsService
     * on demand, drives the paired phone over Binder + ParcelFileDescriptor pipes, and unbinds
     * cleanly after IDLE_UNBIND_DELAY_MS of inactivity so standby drain stays 0 mAh.
     */
    static final class BinderDfsBackend implements FtpBackend {
        private static final ComponentName DFS_SERVICE = new ComponentName(
                "com.oplus.dfs", "com.oplus.dfs.service.DfsService");
        private final Object lock = new Object();
        private final AtomicInteger activeSessions = new AtomicInteger(0);
        private final MetadataCache metadataCache = new MetadataCache();
        private final ExecutorService pipeWriterPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "TabS9DfsPipeWriter");
            t.setDaemon(true);
            return t;
        });

        private Handler idleHandler;
        private Runnable pendingUnbind;
        private IBinder dfsBinder;
        private ServiceConnection activeConnection;
        private CountDownLatch bindLatch;
        private boolean bindingInProgress;
        private volatile long lastReadyConfirmedMs;

        @Override
        public void onSessionOpened() {
            int count = activeSessions.incrementAndGet();
            synchronized (lock) {
                cancelPendingUnbindLocked();
            }
            Log.i(TAG, "DFS FTP session opened (active=" + count + ")");
        }

        @Override
        public void onSessionClosed() {
            int count = activeSessions.decrementAndGet();
            if (count <= 0) {
                activeSessions.set(0);
                synchronized (lock) {
                    scheduleIdleUnbindLocked();
                }
            }
            Log.i(TAG, "DFS FTP session closed (active=" + Math.max(0, count) + ")");
        }

        @Override
        public void onServerStopped() {
            activeSessions.set(0);
            unbindDfs("FTP server stopped");
        }

        private void cancelPendingUnbindLocked() {
            if (idleHandler != null && pendingUnbind != null) {
                idleHandler.removeCallbacks(pendingUnbind);
            }
            pendingUnbind = null;
        }

        private void scheduleIdleUnbindLocked() {
            cancelPendingUnbindLocked();
            if (dfsBinder == null && activeConnection == null) {
                return;
            }
            if (idleHandler == null) {
                HandlerThread ht = new HandlerThread("TabS9DfsFtpIdle");
                ht.start();
                idleHandler = new Handler(ht.getLooper());
            }
            Runnable task = () -> {
                if (activeSessions.get() > 0) {
                    return;
                }
                unbindDfs("idle " + (IDLE_UNBIND_DELAY_MS / 1000L) + "s");
            };
            pendingUnbind = task;
            idleHandler.postDelayed(task, IDLE_UNBIND_DELAY_MS);
        }

        private IBinder getOrBindDfsBinder() {
            CountDownLatch waitLatch;
            synchronized (lock) {
                cancelPendingUnbindLocked();
                if (dfsBinder != null && dfsBinder.isBinderAlive()) {
                    return dfsBinder;
                }
                if (bindingInProgress && bindLatch != null) {
                    waitLatch = bindLatch;
                } else {
                    Context ctx = CompatSupport.currentApplication();
                    if (ctx == null) {
                        Log.w(TAG, "DFS FTP: no application context available for binding DfsService");
                        return null;
                    }
                    unbindQuietlyLocked(ctx);
                    final CountDownLatch latch = new CountDownLatch(1);
                    ServiceConnection conn = new ServiceConnection() {
                        @Override
                        public void onServiceConnected(ComponentName name, IBinder service) {
                            synchronized (lock) {
                                dfsBinder = service;
                                bindingInProgress = false;
                            }
                            try {
                                service.linkToDeath(() -> {
                                    synchronized (lock) {
                                        if (dfsBinder == service) {
                                            dfsBinder = null;
                                        }
                                    }
                                    Log.i(TAG, "DFS FTP: DfsService binder died");
                                    if (activeSessions.get() <= 0) {
                                        unbindDfs("binder died while idle");
                                    }
                                }, 0);
                            } catch (RemoteException ignored) {
                            }
                            latch.countDown();
                            Log.i(TAG, "DFS FTP: bound to com.oplus.dfs/.service.DfsService");
                        }

                        @Override
                        public void onServiceDisconnected(ComponentName name) {
                            synchronized (lock) {
                                dfsBinder = null;
                                bindingInProgress = false;
                            }
                            latch.countDown();
                        }
                    };
                    Intent intent = new Intent().setComponent(DFS_SERVICE);
                    boolean ok;
                    try {
                        ok = ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE);
                    } catch (Throwable error) {
                        Log.w(TAG, "DFS FTP: bindService(DfsService) threw", error);
                        ok = false;
                    }
                    if (!ok) {
                        Log.w(TAG, "DFS FTP: bindService(DfsService) returned false");
                        return null;
                    }
                    activeConnection = conn;
                    bindLatch = latch;
                    bindingInProgress = true;
                    waitLatch = latch;
                }
            }
            try {
                waitLatch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
            synchronized (lock) {
                return (dfsBinder != null && dfsBinder.isBinderAlive()) ? dfsBinder : null;
            }
        }

        private void unbindDfs(String reason) {
            Context ctx = CompatSupport.currentApplication();
            synchronized (lock) {
                cancelPendingUnbindLocked();
                if (activeConnection == null && dfsBinder == null) {
                    return;
                }
                unbindQuietlyLocked(ctx);
            }
            Log.i(TAG, "DFS FTP: unbound DfsService (" + reason + ")");
        }

        private void unbindQuietlyLocked(Context ctx) {
            ServiceConnection conn = activeConnection;
            activeConnection = null;
            dfsBinder = null;
            bindingInProgress = false;
            bindLatch = null;
            lastReadyConfirmedMs = 0L;
            metadataCache.clear();
            if (conn != null && ctx != null) {
                try {
                    ctx.unbindService(conn);
                } catch (Throwable ignored) {
                }
            }
        }

        private void invalidateBinder(IBinder stale) {
            synchronized (lock) {
                if (dfsBinder == stale) {
                    dfsBinder = null;
                    lastReadyConfirmedMs = 0L;
                    metadataCache.clear();
                }
            }
        }

        @Override
        public int ensureConnected(int timeoutMs) {
            IBinder binder = getOrBindDfsBinder();
            if (binder == null) {
                return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
            }
            long nowMs = System.currentTimeMillis();
            if (binder.isBinderAlive() && nowMs - lastReadyConfirmedMs < READY_CACHE_TTL_MS) {
                return DfsFtpBridgeProtocol.STATUS_OK;
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DfsFtpBridgeProtocol.INTERFACE_DESCRIPTOR);
                data.writeInt(timeoutMs);
                if (!binder.transact(DfsFtpBridgeProtocol.TX_ENSURE_CONNECTED, data, reply, 0)) {
                    lastReadyConfirmedMs = 0L;
                    return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
                }
                reply.readException();
                int rc = reply.readInt();
                if (rc == DfsFtpBridgeProtocol.STATUS_OK) {
                    lastReadyConfirmedMs = System.currentTimeMillis();
                } else {
                    lastReadyConfirmedMs = 0L;
                }
                return rc;
            } catch (RemoteException dead) {
                invalidateBinder(binder);
                return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        @Override
        public List<DfsFtpBridgeProtocol.DfsEntry> listDir(String normalizedPath) {
            long nowMs = System.currentTimeMillis();
            List<DfsFtpBridgeProtocol.DfsEntry> cached = metadataCache.getDir(normalizedPath, nowMs);
            if (cached != null) {
                return cached;
            }
            IBinder binder = getOrBindDfsBinder();
            if (binder == null) {
                return null;
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DfsFtpBridgeProtocol.INTERFACE_DESCRIPTOR);
                data.writeString(normalizedPath);
                if (!binder.transact(DfsFtpBridgeProtocol.TX_LIST_DIR, data, reply, 0)) {
                    return null;
                }
                reply.readException();
                int status = reply.readInt();
                if (status != DfsFtpBridgeProtocol.STATUS_OK) {
                    if (status == DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED) {
                        lastReadyConfirmedMs = 0L;
                    }
                    return null;
                }
                int count = reply.readInt();
                List<DfsFtpBridgeProtocol.DfsEntry> out = new ArrayList<>(Math.max(0, count));
                for (int i = 0; i < count; i++) {
                    String name = reply.readString();
                    boolean isDir = reply.readInt() != 0;
                    long size = reply.readLong();
                    long mtimeSec = reply.readLong();
                    out.add(new DfsFtpBridgeProtocol.DfsEntry(name, isDir, size, mtimeSec));
                }
                long doneMs = System.currentTimeMillis();
                lastReadyConfirmedMs = doneMs;
                metadataCache.putDir(normalizedPath, out, doneMs);
                return out;
            } catch (RemoteException dead) {
                invalidateBinder(binder);
                return null;
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        @Override
        public DfsFtpBridgeProtocol.DfsEntry stat(String normalizedPath) {
            long nowMs = System.currentTimeMillis();
            DfsFtpBridgeProtocol.DfsEntry cached = metadataCache.getEntry(normalizedPath, nowMs);
            if (cached != null) {
                return cached;
            }
            IBinder binder = getOrBindDfsBinder();
            if (binder == null) {
                return null;
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DfsFtpBridgeProtocol.INTERFACE_DESCRIPTOR);
                data.writeString(normalizedPath);
                if (!binder.transact(DfsFtpBridgeProtocol.TX_STAT, data, reply, 0)) {
                    return null;
                }
                reply.readException();
                int status = reply.readInt();
                if (status != DfsFtpBridgeProtocol.STATUS_OK) {
                    if (status == DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED) {
                        lastReadyConfirmedMs = 0L;
                    }
                    return null;
                }
                boolean isDir = reply.readInt() != 0;
                long size = reply.readLong();
                long mtimeSec = reply.readLong();
                DfsFtpBridgeProtocol.DfsEntry entry = new DfsFtpBridgeProtocol.DfsEntry(
                        DfsFtpBridgeProtocol.baseName(normalizedPath), isDir, size, mtimeSec);
                long doneMs = System.currentTimeMillis();
                lastReadyConfirmedMs = doneMs;
                metadataCache.putEntry(normalizedPath, entry, doneMs);
                return entry;
            } catch (RemoteException dead) {
                invalidateBinder(binder);
                return null;
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        @Override
        public InputStream openRead(String normalizedPath, long offset) throws IOException {
            IBinder binder = getOrBindDfsBinder();
            if (binder == null) {
                return null;
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DfsFtpBridgeProtocol.INTERFACE_DESCRIPTOR);
                data.writeString(normalizedPath);
                data.writeLong(Math.max(0L, offset));
                if (!binder.transact(DfsFtpBridgeProtocol.TX_OPEN_READ_PIPE, data, reply, 0)) {
                    return null;
                }
                reply.readException();
                int status = reply.readInt();
                if (status != DfsFtpBridgeProtocol.STATUS_OK) {
                    if (status == DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED) {
                        lastReadyConfirmedMs = 0L;
                    } else if (status == DfsFtpBridgeProtocol.STATUS_NOT_FOUND) {
                        metadataCache.invalidatePathAndParent(normalizedPath);
                    }
                    return null;
                }
                lastReadyConfirmedMs = System.currentTimeMillis();
                int hasFd = reply.readInt();
                if (hasFd == 0) {
                    return null;
                }
                ParcelFileDescriptor pfd = ParcelFileDescriptor.CREATOR.createFromParcel(reply);
                return new ParcelFileDescriptor.AutoCloseInputStream(pfd);
            } catch (RemoteException dead) {
                invalidateBinder(binder);
                throw new IOException("DfsService read pipe failed", dead);
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        @Override
        public int writeFile(String normalizedPath, InputStream source) throws IOException {
            IBinder binder = getOrBindDfsBinder();
            if (binder == null) {
                return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
            }
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            ParcelFileDescriptor readEnd = pipe[0];
            ParcelFileDescriptor writeEnd = pipe[1];

            final IOException[] copyError = new IOException[1];
            CountDownLatch writerDone = new CountDownLatch(1);
            pipeWriterPool.execute(() -> {
                try (OutputStream pipeOut = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                    byte[] buf = new byte[IO_BUFFER_SIZE];
                    int n;
                    while ((n = source.read(buf)) >= 0) {
                        if (n > 0) {
                            pipeOut.write(buf, 0, n);
                        }
                    }
                    pipeOut.flush();
                } catch (IOException ioe) {
                    copyError[0] = ioe;
                } finally {
                    writerDone.countDown();
                }
            });

            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DfsFtpBridgeProtocol.INTERFACE_DESCRIPTOR);
                data.writeString(normalizedPath);
                readEnd.writeToParcel(data, 0);
                // Close our copy of readEnd right after parceling so EOF propagates cleanly.
                closeQuietly(readEnd);
                if (!binder.transact(DfsFtpBridgeProtocol.TX_WRITE_FROM_PIPE, data, reply, 0)) {
                    return DfsFtpBridgeProtocol.STATUS_IO_ERROR;
                }
                reply.readException();
                int status = reply.readInt();
                try {
                    writerDone.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                if (copyError[0] != null) {
                    throw copyError[0];
                }
                metadataCache.invalidatePathAndParent(normalizedPath);
                return status;
            } catch (RemoteException dead) {
                invalidateBinder(binder);
                return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
            } finally {
                closeQuietly(readEnd);
                data.recycle();
                reply.recycle();
            }
        }

        @Override
        public int mkdir(String normalizedPath) {
            int rc = simplePathTx(DfsFtpBridgeProtocol.TX_MKDIR, normalizedPath, null);
            metadataCache.invalidatePathAndParent(normalizedPath);
            return rc;
        }

        @Override
        public int rmdir(String normalizedPath) {
            int rc = simplePathTx(DfsFtpBridgeProtocol.TX_RMDIR, normalizedPath, null);
            metadataCache.invalidatePathAndParent(normalizedPath);
            return rc;
        }

        @Override
        public int delete(String normalizedPath) {
            int rc = simplePathTx(DfsFtpBridgeProtocol.TX_UNLINK, normalizedPath, null);
            metadataCache.invalidatePathAndParent(normalizedPath);
            return rc;
        }

        @Override
        public int rename(String oldNormalizedPath, String newNormalizedPath) {
            int rc = simplePathTx(DfsFtpBridgeProtocol.TX_RENAME, oldNormalizedPath, newNormalizedPath);
            metadataCache.invalidatePathAndParent(oldNormalizedPath);
            metadataCache.invalidatePathAndParent(newNormalizedPath);
            return rc;
        }

        private int simplePathTx(int code, String path1, String path2) {
            IBinder binder = getOrBindDfsBinder();
            if (binder == null) {
                return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DfsFtpBridgeProtocol.INTERFACE_DESCRIPTOR);
                data.writeString(path1);
                if (path2 != null) {
                    data.writeString(path2);
                }
                if (!binder.transact(code, data, reply, 0)) {
                    return DfsFtpBridgeProtocol.STATUS_IO_ERROR;
                }
                reply.readException();
                return reply.readInt();
            } catch (RemoteException dead) {
                invalidateBinder(binder);
                return DfsFtpBridgeProtocol.STATUS_NOT_CONNECTED;
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
    }
}

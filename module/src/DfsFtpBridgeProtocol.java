package local.tabs9.opluscompat;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Shared protocol constants, path canonicalization, and FTP wire formatters for the local
 * loopback FTP-to-DFS bridge (com.heytap.accessory <-> com.oplus.dfs).
 *
 * Pure Java (zero Android framework dependencies) so every path, MLSD/LIST/MDTM formatter,
 * and PASV/EPSV helper is directly verified in JVM property tests.
 */
final class DfsFtpBridgeProtocol {
    static final String INTERFACE_DESCRIPTOR = "local.tabs9.opluscompat.IDfsFtpBridge";
    static final String LOOPBACK_HOST = "127.0.0.1";
    static final int DEFAULT_FTP_PORT = 2121;
    static final String AUTO_DEVICE_WILDCARD = "*";

    // Custom Binder transaction codes handled by DfsCompat inside com.oplus.dfs's IDfsService$Stub.
    // FIRST_CALL_TRANSACTION is 1; 901..910 stay far above IDfsService's native AIDL codes (1..4).
    static final int TX_ENSURE_CONNECTED = 901;
    static final int TX_LIST_DIR = 902;
    static final int TX_STAT = 903;
    static final int TX_OPEN_READ_PIPE = 904;
    static final int TX_WRITE_FROM_PIPE = 905;
    static final int TX_MKDIR = 906;
    static final int TX_RMDIR = 907;
    static final int TX_UNLINK = 908;
    static final int TX_RENAME = 909;
    static final int TX_STATUS = 910;

    static final int STATUS_OK = 0;
    static final int STATUS_NOT_CONNECTED = -1;
    static final int STATUS_NOT_FOUND = -2;
    static final int STATUS_IO_ERROR = -5;
    static final int STATUS_ALREADY_EXISTS = -17;
    static final int STATUS_NOT_DIR = -20;
    static final int STATUS_IS_DIR = -21;
    static final int STATUS_INVALID_ARG = -22;

    private static final String[] UNIX_MONTHS = {
        "Jan", "Feb", "Mar", "Apr", "May", "Jun",
        "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"
    };
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    static final class DfsEntry {
        final String name;
        final boolean isDir;
        final long size;
        final long mtimeSec;

        DfsEntry(String name, boolean isDir, long size, long mtimeSec) {
            this.name = name != null ? name : "";
            this.isDir = isDir;
            this.size = Math.max(0L, size);
            this.mtimeSec = Math.max(0L, mtimeSec);
        }
    }

    private DfsFtpBridgeProtocol() {}

    /**
     * Resolves an FTP path argument against the current working directory into a canonical
     * POSIX path starting with "/" (never escaping "/", collapsing repeated slashes, resolving
     * "." and "..", and rejecting control characters / NUL bytes).
     *
     * Returns null if the argument contains invalid control characters (CR, LF, NUL).
     */
    static String normalizeFtpPath(String cwd, String rawArg) {
        if (rawArg != null && containsControlChar(rawArg)) {
            return null;
        }
        String base = (cwd == null || cwd.isEmpty() || !cwd.startsWith("/")) ? "/" : cwd;
        String combined;
        if (rawArg == null || rawArg.isEmpty()) {
            combined = base;
        } else {
            String arg = rawArg.replace('\\', '/');
            if (arg.startsWith("/")) {
                combined = arg;
            } else if ("/".equals(base)) {
                combined = "/" + arg;
            } else {
                combined = base + "/" + arg;
            }
        }

        List<String> parts = new ArrayList<>();
        int start = 0;
        int len = combined.length();
        while (start < len) {
            int slash = combined.indexOf('/', start);
            int end = (slash < 0) ? len : slash;
            if (end > start) {
                String seg = combined.substring(start, end);
                if ("..".equals(seg)) {
                    if (!parts.isEmpty()) {
                        parts.remove(parts.size() - 1);
                    }
                } else if (!".".equals(seg)) {
                    parts.add(seg);
                }
            }
            start = (slash < 0) ? len : slash + 1;
        }

        if (parts.isEmpty()) {
            return "/";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            sb.append('/').append(parts.get(i));
        }
        return sb.toString();
    }

    /**
     * Strips leading LIST/NLST/MLSD Unix option tokens such as "-la", "-a", "-al" when an FTP
     * client sends "LIST -la /DCIM" or "LIST -a".
     */
    static String stripListOptions(String rawArg) {
        if (rawArg == null) {
            return "";
        }
        String s = rawArg.trim();
        while (s.startsWith("-")) {
            int sp = s.indexOf(' ');
            if (sp < 0) {
                return "";
            }
            s = s.substring(sp + 1).trim();
        }
        return s;
    }

    /**
     * Converts a canonical FTP path ("/" or "/DCIM/Camera") into the FuseFS virtual path
     * ("/<deviceId>" or "/<deviceId>/DCIM/Camera") expected by FuseFS callbacks and a7.e dentry.
     */
    static String toFusePath(String deviceId, String normalizedFtpPath) {
        if (deviceId == null || deviceId.isEmpty() || deviceId.indexOf('/') >= 0) {
            return null;
        }
        String norm = normalizeFtpPath("/", normalizedFtpPath);
        if (norm == null) {
            return null;
        }
        if ("/".equals(norm)) {
            return "/" + deviceId;
        }
        return "/" + deviceId + norm;
    }

    /**
     * Converts a canonical FTP directory path ("/", "/DCIM", "/DCIM/Camera") into Android
     * MediaStore.MediaColumns.RELATIVE_PATH format ("", "DCIM/", "DCIM/Camera/").
     */
    static String toMediaStoreRelativePath(String normalizedFtpPath) {
        String norm = normalizeFtpPath("/", normalizedFtpPath);
        if (norm == null || "/".equals(norm)) {
            return "";
        }
        return norm.substring(1) + "/";
    }

    static String parentPath(String normalizedFtpPath) {
        String norm = normalizeFtpPath("/", normalizedFtpPath);
        if (norm == null || "/".equals(norm)) {
            return "/";
        }
        int lastSlash = norm.lastIndexOf('/');
        return lastSlash <= 0 ? "/" : norm.substring(0, lastSlash);
    }

    static String baseName(String normalizedFtpPath) {
        String norm = normalizeFtpPath("/", normalizedFtpPath);
        if (norm == null || "/".equals(norm)) {
            return "";
        }
        int lastSlash = norm.lastIndexOf('/');
        return lastSlash < 0 ? norm : norm.substring(lastSlash + 1);
    }

    static String formatMdtm(long mtimeSec) {
        long ms = mtimeSec > 0L ? mtimeSec * 1000L : 0L;
        Calendar cal = Calendar.getInstance(UTC, Locale.US);
        cal.setTimeInMillis(ms);
        return String.format(Locale.US, "%04d%02d%02d%02d%02d%02d",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
                cal.get(Calendar.HOUR_OF_DAY),
                cal.get(Calendar.MINUTE),
                cal.get(Calendar.SECOND));
    }

    static String formatMlsdLine(DfsEntry entry) {
        String safeName = sanitizeDisplayName(entry.name);
        String type = entry.isDir ? "dir" : "file";
        return "type=" + type + ";size=" + entry.size + ";modify="
                + formatMdtm(entry.mtimeSec) + "; " + safeName + "\r\n";
    }

    static String formatMlstFacts(DfsEntry entry, String fullPath) {
        String type = entry.isDir ? ("/".equals(fullPath) ? "cdir" : "dir") : "file";
        return " type=" + type + ";size=" + entry.size + ";modify="
                + formatMdtm(entry.mtimeSec) + "; " + fullPath;
    }

    static String formatListLine(DfsEntry entry, long nowMs) {
        String safeName = sanitizeDisplayName(entry.name);
        String perms = entry.isDir ? "drwxr-xr-x" : "-rw-r--r--";
        long entryMs = entry.mtimeSec > 0L ? entry.mtimeSec * 1000L : nowMs;
        Calendar cal = Calendar.getInstance(UTC, Locale.US);
        cal.setTimeInMillis(entryMs);
        String mon = UNIX_MONTHS[cal.get(Calendar.MONTH)];
        int day = cal.get(Calendar.DAY_OF_MONTH);
        long sixMonthsMs = 180L * 24L * 3600L * 1000L;
        String timeOrYear;
        if (Math.abs(nowMs - entryMs) > sixMonthsMs) {
            timeOrYear = String.format(Locale.US, " %04d", cal.get(Calendar.YEAR));
        } else {
            timeOrYear = String.format(Locale.US, "%02d:%02d",
                    cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
        }
        return String.format(Locale.US, "%s 1 phone phone %12d %s %2d %s %s\r\n",
                perms, entry.size, mon, day, timeOrYear, safeName);
    }

    static String formatPasvReply(int port) {
        int p1 = (port >>> 8) & 0xFF;
        int p2 = port & 0xFF;
        return "227 Entering Passive Mode (127,0,0,1," + p1 + "," + p2 + ")";
    }

    static String formatEpsvReply(int port) {
        return "229 Entering Extended Passive Mode (|||" + port + "|)";
    }

    static boolean containsControlChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\0' || c == '\r' || c == '\n') {
                return true;
            }
        }
        return false;
    }

    static String sanitizeDisplayName(String name) {
        if (name == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c != '\0' && c != '\r' && c != '\n') {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}

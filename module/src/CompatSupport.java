package local.tabs9.opluscompat;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import java.io.Closeable;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/**
 * Shared low-level utilities used across compat modules to eliminate duplicated
 * reflection, AppPlatformSettingsProvider IPC, MAC/IP/P2P validation, and hex codecs.
 */
final class CompatSupport {
    static final String TAG = "TabS9Oplus";
    static final Uri APP_SETTINGS_URI = Uri.parse("content://com.oplus.appplatform.settings");

    private static volatile Method cachedCurrentApplication;
    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();
    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();

    private CompatSupport() {}

    static Context currentApplication() {
        try {
            Method m = cachedCurrentApplication;
            if (m == null) {
                m = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
                cachedCurrentApplication = m;
            }
            return (Context) m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String getGlobalSetting(ContentResolver resolver, String key) {
        if (resolver == null || TextUtils.isEmpty(key)) return null;
        try {
            Bundle res = resolver.call(APP_SETTINGS_URI, "GET_global", key, null);
            return res != null ? res.getString("value") : null;
        } catch (Throwable error) {
            Log.w(TAG, "AppSettings GET_global failed for " + key + ": " + error.getMessage());
            return null;
        }
    }

    static String getGlobalSetting(Context context, String key) {
        return context == null ? null : getGlobalSetting(context.getContentResolver(), key);
    }

    static boolean putGlobalSetting(Context context, String key, String value) {
        if (context == null || TextUtils.isEmpty(key)) return false;
        try {
            Bundle extras = new Bundle();
            extras.putString("value", value);
            context.getContentResolver().call(APP_SETTINGS_URI, "PUT_global", key, extras);
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "AppSettings PUT_global failed for " + key + ": " + error.getMessage());
            return false;
        }
    }

    static boolean getGlobalBoolean(ContentResolver resolver, String key, boolean defaultValue) {
        String val = getGlobalSetting(resolver, key);
        if (val == null || val.isEmpty()) return defaultValue;
        return !"0".equals(val) && !"false".equalsIgnoreCase(val);
    }

    static boolean getGlobalBoolean(Context context, String key, boolean defaultValue) {
        return context == null ? defaultValue
                : getGlobalBoolean(context.getContentResolver(), key, defaultValue);
    }

    static boolean isValidMac(String mac) {
        return mac != null && mac.length() == 17
                && !"02:00:00:00:00:00".equals(mac)
                && !"00:00:00:00:00:00".equals(mac);
    }

    /**
     * Validates a Wi-Fi Direct gateway IPv4 address: any RFC 1918 private IPv4
     * excluding the BT TAP subnet (192.168.199.0/24), vdata0 (10.250.0.0/30),
     * and native Ethernet eth9 (10.250.1.0/30).
     */
    static boolean isValidP2pGateway(String ip) {
        if (TextUtils.isEmpty(ip)) return false;
        String trimmed = ip.trim();
        String[] parts = trimmed.split("\\.");
        if (parts.length != 4) return false;
        int[] o = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) return false;
            int v = 0;
            for (int j = 0; j < parts[i].length(); j++) {
                char c = parts[i].charAt(j);
                if (c < '0' || c > '9') return false;
                v = v * 10 + (c - '0');
            }
            if (v > 255) return false;
            o[i] = v;
        }
        if (o[0] == 192 && o[1] == 168 && o[2] == 199) return false;
        if (o[0] == 10 && o[1] == 250 && (o[2] == 0 || o[2] == 1) && o[3] < 4) return false;
        return o[0] == 10
                || (o[0] == 172 && o[1] >= 16 && o[1] <= 31)
                || (o[0] == 192 && o[1] == 168);
    }

    /** Strips optional %iface zone suffix from an IPv6 literal. */
    static String stripIpv6Zone(String ip) {
        if (TextUtils.isEmpty(ip)) return "";
        String trimmed = ip.trim();
        int pct = trimmed.indexOf('%');
        return pct >= 0 ? trimmed.substring(0, pct) : trimmed;
    }

    /**
     * Validates a Wi-Fi Direct gateway IPv6 address (typically link-local fe80::...
     * or global/ULA unicast, excluding loopback, multicast, unspecified, and our
     * internal eth9/vdata0 ULA prefix fd59:7ab9::/32).
     */
    static boolean isValidP2pGateway6(String ip) {
        String clean = stripIpv6Zone(ip);
        if (clean.isEmpty() || !clean.contains(":") || clean.length() > 45) return false;
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F') || c == ':';
            if (!ok) return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(clean);
            if (!(addr instanceof Inet6Address)) return false;
            if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isMulticastAddress()) {
                return false;
            }
            byte[] b = addr.getAddress();
            if ((b[0] & 0xFF) == 0xFD && (b[1] & 0xFF) == 0x59
                    && (b[2] & 0xFF) == 0x7A && (b[3] & 0xFF) == 0xB9) {
                return false;
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Returns non-loopback IPv6 addresses assigned to the given Linux interface (zone stripped). */
    static List<String> getInterfaceIpv6Addrs(String iface) {
        List<String> result = new ArrayList<>();
        if (TextUtils.isEmpty(iface)) return result;
        try {
            NetworkInterface ni = NetworkInterface.getByName(iface);
            if (ni == null || !ni.isUp()) return result;
            Enumeration<InetAddress> addrs = ni.getInetAddresses();
            while (addrs.hasMoreElements()) {
                InetAddress addr = addrs.nextElement();
                if (addr instanceof Inet6Address && !addr.isLoopbackAddress() && !addr.isMulticastAddress()) {
                    String host = stripIpv6Zone(addr.getHostAddress());
                    if (!host.isEmpty()) result.add(host);
                }
            }
        } catch (Throwable ignored) {}
        return result;
    }

    static byte[] parseMacBytes(String mac) {
        if (!isValidMac(mac)) return null;
        String[] parts = mac.split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        for (int i = 0; i < 6; i++) {
            try {
                out[i] = (byte) Integer.parseInt(parts[i], 16);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return out;
    }

    /** Validates a Linux Wi-Fi Direct group interface name (e.g. p2p-wlan0-0, p2p-p2p0-0). */
    static boolean isValidP2pIface(String iface) {
        if (TextUtils.isEmpty(iface)) return false;
        String trimmed = iface.trim();
        if (!trimmed.startsWith("p2p-") || trimmed.length() > 15) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    static String findActiveP2pIface(boolean requireIpv4) {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                String name = ni.getName();
                if (!isValidP2pIface(name)) continue;
                if (!requireIpv4) return name;
                if (!ni.isUp()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return name;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    static String toHex(byte[] bytes, boolean upper, int maxBytes) {
        if (bytes == null || bytes.length == 0) return "";
        int n = maxBytes > 0 ? Math.min(bytes.length, maxBytes) : bytes.length;
        char[] table = upper ? HEX_UPPER : HEX_LOWER;
        char[] out = new char[n * 2];
        for (int i = 0; i < n; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = table[v >>> 4];
            out[i * 2 + 1] = table[v & 0x0F];
        }
        String s = new String(out);
        return (maxBytes > 0 && bytes.length > maxBytes) ? (s + "...") : s;
    }

    static String toUpperHex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        return toHex(bytes, true, 0);
    }

    static String normalizeHex(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim().toUpperCase(Locale.US);
        if (trimmed.isEmpty() || (trimmed.length() & 1) != 0) return null;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'))) return null;
        }
        return trimmed;
    }

    static byte[] decodeHex(String hex) {
        if (hex == null || hex.isEmpty() || (hex.length() & 1) != 0) return null;
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Throwable ignored) {}
    }
}

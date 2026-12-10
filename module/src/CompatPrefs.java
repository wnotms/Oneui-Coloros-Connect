package local.tabs9.opluscompat;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;
import org.json.JSONObject;

/**
 * Centralized keys and accessors for user-configurable compatibility switches and
 * cross-process runtime state persisted in AppPlatformSettingsProvider (global table).
 */
final class CompatPrefs {
    static final Uri SETTINGS_URI = CompatSupport.APP_SETTINGS_URI;
    static final String KEY_NOTIFY_APP_RELAY = "tabs9_notify_app_relay";
    static final String KEY_PEER_APP_RELAY = "tabs9_peer_app_relay";
    static final String KEY_CAST_HIGH_RES = "tabs9_cast_high_res";
    static final String KEY_SHARE_IPV6 = "tabs9_share_ipv6";
    static final String KEY_DFS_FTP_ENABLED = "tabs9_dfs_ftp_enabled";
    static final String KEY_P2P_GO_MAC = "tabs9_p2p_go_mac";
    static final String KEY_BT_MAC_PREFIX = "tabs9_bt_mac_";

    private CompatPrefs() {}

    static boolean isAppRelayNotificationEnabled(Context context) {
        return CompatSupport.getGlobalBoolean(context, KEY_NOTIFY_APP_RELAY, true);
    }

    static boolean isPeerAppRelayEnabled(Context context) {
        return CompatSupport.getGlobalBoolean(context, KEY_PEER_APP_RELAY, true);
    }

    static void setPeerAppRelayEnabled(Context context, boolean enabled) {
        CompatSupport.putGlobalSetting(context, KEY_PEER_APP_RELAY, enabled ? "1" : "0");
    }

    /** Parses a ColorOS DataBus switch value (0/1, "0"/"1", "\"0\"", true/false). */
    static Boolean parseSwitchFlag(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return null;
        if (raw instanceof Boolean) return (Boolean) raw;
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            return (Double.isNaN(d) || Double.isInfinite(d)) ? null : (d != 0.0d);
        }
        String s = String.valueOf(raw).trim();
        while (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.isEmpty()) return null;
        if ("0".equals(s) || "false".equalsIgnoreCase(s)) return Boolean.FALSE;
        if ("1".equals(s) || "true".equalsIgnoreCase(s)) return Boolean.TRUE;
        try {
            double d = Double.parseDouble(s);
            return (Double.isNaN(d) || Double.isInfinite(d)) ? null : (d != 0.0d);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * Extracts the phone's App Relay switch boolean from a ColorOS DataBus JSON payload
     * (handles standalone Notice_AppRelay, PhoneSetAppRelayStatus, switchStatus, and
     * connectedUniteMessage). Returns null if the payload does not carry App Relay state.
     */
    static Boolean extractPeerAppRelayFromPayload(String payload) {
        if (TextUtils.isEmpty(payload)
                || (!payload.contains("Notice_AppRelay") && !payload.contains("PhoneSetAppRelayStatus"))) {
            return null;
        }
        String trimmed = payload.trim();
        if (!trimmed.startsWith("{")) return null;
        try {
            JSONObject obj = new JSONObject(trimmed);
            String key = obj.optString("key", "");
            if ("Notice_AppRelay".equals(key) || "PhoneSetAppRelayStatus".equals(key)) {
                return parseSwitchFlag(obj.opt("value"));
            }
            if ("switchStatus".equals(key)) {
                String nested = obj.optString("value", "");
                if (!TextUtils.isEmpty(nested)) {
                    JSONObject sw = new JSONObject(nested);
                    if (sw.has("Notice_AppRelay")) return parseSwitchFlag(sw.opt("Notice_AppRelay"));
                }
            } else if ("connectedUniteMessage".equals(key)) {
                String nested = obj.optString("value", "");
                if (!TextUtils.isEmpty(nested)) {
                    JSONObject unite = new JSONObject(nested);
                    String swStr = unite.optString("switchStatus", "");
                    if (!TextUtils.isEmpty(swStr)) {
                        JSONObject sw = new JSONObject(swStr);
                        if (sw.has("Notice_AppRelay")) return parseSwitchFlag(sw.opt("Notice_AppRelay"));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    static boolean isCastHighResEnabled(ContentResolver resolver) {
        return CompatSupport.getGlobalBoolean(resolver, KEY_CAST_HIGH_RES, true);
    }

    static boolean isDfsFtpEnabled(Context context) {
        return CompatSupport.getGlobalBoolean(context, KEY_DFS_FTP_ENABLED, true);
    }
}

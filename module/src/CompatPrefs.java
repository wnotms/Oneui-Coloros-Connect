package local.tabs9.opluscompat;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

/**
 * Centralized keys and accessors for user-configurable compatibility switches and
 * cross-process runtime state persisted in AppPlatformSettingsProvider (global table).
 */
final class CompatPrefs {
    static final Uri SETTINGS_URI = CompatSupport.APP_SETTINGS_URI;
    static final String KEY_NOTIFY_DATA = "tabs9_notify_vpn";
    static final String KEY_NOTIFY_APP_RELAY = "tabs9_notify_app_relay";
    static final String KEY_CAST_HIGH_RES = "tabs9_cast_high_res";
    static final String KEY_P2P_GO_MAC = "tabs9_p2p_go_mac";
    static final String KEY_BT_MAC_PREFIX = "tabs9_bt_mac_";

    private CompatPrefs() {}

    static boolean isDataNotificationEnabled(Context context) {
        return CompatSupport.getGlobalBoolean(context, KEY_NOTIFY_DATA, true);
    }

    static boolean isAppRelayNotificationEnabled(Context context) {
        return CompatSupport.getGlobalBoolean(context, KEY_NOTIFY_APP_RELAY, true);
    }

    static boolean isCastHighResEnabled(ContentResolver resolver) {
        return CompatSupport.getGlobalBoolean(resolver, KEY_CAST_HIGH_RES, true);
    }
}

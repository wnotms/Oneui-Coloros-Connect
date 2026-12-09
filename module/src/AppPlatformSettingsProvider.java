package local.tabs9.opluscompat;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.text.TextUtils;
import android.util.Log;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Local ColorOS AppSettings provider (content://com.oplus.appplatform.settings)
 * scoped strictly to the four OEM interconnectivity packages on Tab S9.
 * Allows PadConnect, OPSynergy, and AccessoryFramework to persist and share
 * switch states (app relay, notification sync, clipboard sync, photo sync,
 * auto-connect, mirror state) across processes on One UI 7.
 */
public final class AppPlatformSettingsProvider extends ContentProvider {
    private static final String TAG = "TabS9Oplus";
    private static final String AUTHORITY = "com.oplus.appplatform.settings";
    private static final Set<String> ALLOWED_PACKAGES = new HashSet<>(Arrays.asList(
            "com.oplus.padconnect",
            "com.oplus.linker",
            "com.heytap.accessory",
            "com.oplus.ndsf",
            "com.oplus.dfs"));

    // Verified against the four APKs in the matching ColorOS tablet firmware.
    private static final byte[] PLATFORM_CERT = CompatSupport.decodeHex(
            "FC98DAE63AD39626C8C67FBE83F2F06F74932A9CD146B92CECFC6A047A904386");
    private static final byte[] DSF_CERT = CompatSupport.decodeHex(
            "B0A9BBFC05EEE5E7D0A2C97C030586E15BB3301152078F54473BB82DF6D8C818");

    @Override
    public boolean onCreate() {
        return true;
    }

    private String enforceAllowedCaller() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid() || uid == 0) return null;
        Context context = getContext();
        if (context != null) {
            PackageManager pm = context.getPackageManager();
            String[] pkgs = pm.getPackagesForUid(uid);
            if (pkgs != null) {
                for (String pkg : pkgs) {
                    if (ALLOWED_PACKAGES.contains(pkg) && pm.hasSigningCertificate(pkg,
                            ("com.oplus.ndsf".equals(pkg) || "com.oplus.dfs".equals(pkg))
                                    ? DSF_CERT : PLATFORM_CERT,
                            PackageManager.CERT_INPUT_SHA256)) return pkg;
                }
            }
        }
        throw new SecurityException("Unauthorized caller uid=" + uid + " for " + AUTHORITY);
    }

    private static String normalizeTable(String table) {
        return "global".equals(table) ? "global"
                : "system".equals(table) ? "system" : "secure";
    }

    private SharedPreferences prefs(String table) {
        Context context = getContext();
        return context.getSharedPreferences("appplatform_" + normalizeTable(table), Context.MODE_PRIVATE);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        String caller = enforceAllowedCaller();
        if (method == null || TextUtils.isEmpty(arg)) return null;
        if (method.startsWith("GET_")) {
            String table = normalizeTable(method.substring(4));
            String value = prefs(table).getString(arg, null);
            if (value == null) return null;
            Bundle out = new Bundle();
            out.putString("value", value);
            return out;
        }
        if (method.startsWith("PUT_")) {
            String table = normalizeTable(method.substring(4));
            if (caller != null && arg.startsWith("tabs9_")) {
                boolean accessoryState = "com.heytap.accessory".equals(caller)
                        && (CompatPrefs.KEY_P2P_GO_MAC.equals(arg)
                        || arg.startsWith(CompatPrefs.KEY_BT_MAC_PREFIX));
                boolean peerRelayState = CompatPrefs.KEY_PEER_APP_RELAY.equals(arg)
                        && ("com.oplus.padconnect".equals(caller) || "com.oplus.linker".equals(caller));
                if (!"global".equals(table) || (!accessoryState && !peerRelayState)) {
                    throw new SecurityException("Caller cannot change this module setting");
                }
            }
            String value = extras != null ? extras.getString("value") : null;
            SharedPreferences.Editor editor = prefs(table).edit();
            if (value == null) editor.remove(arg);
            else editor.putString(arg, value);
            editor.apply();
            Context context = getContext();
            if (context != null) {
                Uri notifyUri = new Uri.Builder()
                        .scheme("content")
                        .authority(AUTHORITY)
                        .appendPath(table)
                        .appendPath(arg)
                        .build();
                context.getContentResolver().notifyChange(notifyUri, null);
            }
            Log.d(TAG, "AppSettings " + method + " " + arg);
            return new Bundle();
        }
        return null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        enforceAllowedCaller();
        String table = uri.getPathSegments().isEmpty() ? "secure" : uri.getPathSegments().get(0);
        String key = null;
        if (uri.getPathSegments().size() >= 2) {
            key = uri.getPathSegments().get(1);
        } else if (selectionArgs != null && selectionArgs.length > 0) {
            key = selectionArgs[0];
        }
        MatrixCursor cursor = new MatrixCursor(new String[] {"value"});
        if (!TextUtils.isEmpty(key)) {
            String value = prefs(table).getString(key, null);
            if (value != null) cursor.addRow(new Object[] {value});
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd." + AUTHORITY;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        enforceAllowedCaller();
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        enforceAllowedCaller();
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        enforceAllowedCaller();
        return 0;
    }
}

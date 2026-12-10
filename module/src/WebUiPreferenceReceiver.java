package local.tabs9.opluscompat;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Explicit, non-exported entry point for the KernelSU root WebUI. */
public final class WebUiPreferenceReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String key = intent.getStringExtra("key");
        String value = intent.getStringExtra("value");
        if ((!CompatPrefs.KEY_SHARE_IPV6.equals(key) && !CompatPrefs.KEY_CAST_HIGH_RES.equals(key)
                && !CompatPrefs.KEY_NOTIFY_APP_RELAY.equals(key)
                && !CompatPrefs.KEY_DFS_FTP_ENABLED.equals(key))
                || (!"0".equals(value) && !"1".equals(value))) return;
        if (CompatSupport.putGlobalSetting(context, key, value)) setResultCode(Activity.RESULT_OK);
    }
}

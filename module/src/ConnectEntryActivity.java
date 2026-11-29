package local.tabs9.opluscompat;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

/** Launches the stock ColorOS PadConnect hub from the One UI app drawer and home screen. */
public final class ConnectEntryActivity extends Activity {
    private static final String TAG = "TabS9Oplus";
    private static final ComponentName SETTINGS_HUB = new ComponentName(
            "com.oplus.padconnect", "com.oplus.padconnect.ui.ConnectPadSettingsActivity");
    private static final ComponentName PAIRING_DIALOG = new ComponentName(
            "com.oplus.padconnect", "com.oplus.padconnect.cast.ui.DeviceConnectActivity");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!launch(new Intent().setComponent(SETTINGS_HUB))
                && !launch(new Intent("com.oplus.padconnect.action.SHOW_OLD_CONNECT_DIALOG")
                        .setComponent(PAIRING_DIALOG))) {
            Toast.makeText(this, "PadConnect (com.oplus.padconnect) is not installed", Toast.LENGTH_LONG).show();
        }
        finish();
    }

    private boolean launch(Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException error) {
            Log.w(TAG, "Unable to launch " + intent.getComponent(), error);
            return false;
        }
    }
}

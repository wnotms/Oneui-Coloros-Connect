package local.tabs9.opluscompat;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

/** Launches the OPPO / HeyTap Account hub (com.oplus.account) from One UI launcher. */
public final class AccountEntryActivity extends Activity {
    private static final String TAG = "TabS9Oplus";
    private static final String PKG_ACCOUNT = "com.oplus.account";
    private static final String ACTION_SETTINGS = "com.usercenter.action.activity.settings";
    private static final ComponentName USER_CENTER = new ComponentName(
            PKG_ACCOUNT, "com.platform.account.userinfo.ui.AcUserCenterActivity");
    private static final ComponentName LOGIN_MAIN = new ComponentName(
            PKG_ACCOUNT, "com.platform.account.sign.login.activity.AccountLoginMainActivity");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!launch(new Intent(ACTION_SETTINGS).setPackage(PKG_ACCOUNT))
                && !launch(new Intent().setComponent(USER_CENTER))
                && !launch(new Intent().setComponent(LOGIN_MAIN))) {
            Toast.makeText(this,
                    "\u672a\u5b89\u88c5 OPPO \u8d26\u53f7\u7ec4\u4ef6 (com.oplus.account)",
                    Toast.LENGTH_LONG).show();
        }
        finish();
    }

    private boolean launch(Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException error) {
            Log.w(TAG, "Unable to launch OPPO Account via " + intent, error);
            return false;
        }
    }
}

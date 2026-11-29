package local.tabs9.opluscompat;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;

/**
 * Translucent helper Activity that obtains BLUETOOTH_CONNECT (and optional POST_NOTIFICATIONS)
 * runtime permission before starting VirtualDataEthService for Communication Sharing.
 */
public final class VirtualDataPermissionActivity extends Activity {
    private static final String TAG = "TabS9VDataEth";
    private static final int REQ_BT = 1001;

    private String btAddr;
    private String[] dnsList;
    private int mtu = 1400;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        if (in != null) {
            btAddr = in.getStringExtra(VirtualDataEthService.EXTRA_BT_ADDR);
            dnsList = in.getStringArrayExtra(VirtualDataEthService.EXTRA_DNS);
            mtu = in.getIntExtra(VirtualDataEthService.EXTRA_MTU, 1400);
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "Requesting BLUETOOTH_CONNECT permission from user");
            String[] perms = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED
                    ? new String[]{Manifest.permission.BLUETOOTH_CONNECT}
                    : new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS};
            requestPermissions(perms, REQ_BT);
            return;
        }
        if (btAddr != null && !btAddr.isEmpty()) {
            VirtualDataEthService.startEthService(this, btAddr, dnsList, mtu);
        }
        finish();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "BLUETOOTH_CONNECT granted by user");
            if (btAddr != null && !btAddr.isEmpty()) {
                VirtualDataEthService.startEthService(this, btAddr, dnsList, mtu);
            } else {
                sendBroadcast(new Intent(CommShareTileService.ACTION_VCOMM_TOGGLE)
                        .setPackage("com.oplus.padconnect")
                        .putExtra(CommShareTileService.EXTRA_ENABLE, true),
                        "com.oplus.permission.safe.CONNECTIVITY");
            }
        } else {
            Log.w(TAG, "BLUETOOTH_CONNECT denied; cannot start VirtualDataEthService");
        }
        finish();
    }
}

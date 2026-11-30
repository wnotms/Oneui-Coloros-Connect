package local.tabs9.opluscompat;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;

/**
 * Permission-protected bridge receiver (requires com.oplus.permission.safe.CONNECTIVITY)
 * allowing VirtualCommBridge inside com.oplus.padconnect to control native Ethernet (eth9)
 * Communication Sharing via VirtualDataEthService.
 */
public final class VirtualDataControlReceiver extends BroadcastReceiver {
    private static final String TAG = "TabS9VDataEth";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        Log.i(TAG, "ControlReceiver action=" + action);
        if (CommShareTileService.ACTION_VCOMM_STATE.equals(action)) {
            CommShareTileService.updateState(
                    context,
                    intent.getBooleanExtra(CommShareTileService.EXTRA_OAF_CONNECTED, false),
                    intent.getBooleanExtra(CommShareTileService.EXTRA_READY, false),
                    intent.getBooleanExtra(CommShareTileService.EXTRA_SHARING, false),
                    intent.getBooleanExtra(CommShareTileService.EXTRA_P2P, false));
            return;
        }
        if (ScreenMirrorTileService.ACTION_MIRROR_STATE.equals(action)) {
            ScreenMirrorTileService.updateState(
                    context,
                    intent.getBooleanExtra(ScreenMirrorTileService.EXTRA_CONNECTED, false),
                    intent.getBooleanExtra(ScreenMirrorTileService.EXTRA_MIRRORING, false),
                    intent.getIntExtra(ScreenMirrorTileService.EXTRA_CAST_STATE, 0),
                    intent.getStringExtra(ScreenMirrorTileService.EXTRA_PEER_NAME),
                    intent.getStringExtra(ScreenMirrorTileService.EXTRA_PEER_ID));
            return;
        }
        if (VirtualDataEthService.ACTION_STOP.equals(action)) {
            if (VirtualDataEthService.isServiceRunning()) {
                deliverControlIntent(context, new Intent(context, VirtualDataEthService.class)
                        .setAction(VirtualDataEthService.ACTION_STOP));
            }
            return;
        }
        if (VirtualDataEthService.ACTION_SET_P2P_GW.equals(action)) {
            Intent gw = new Intent(context, VirtualDataEthService.class)
                    .setAction(VirtualDataEthService.ACTION_SET_P2P_GW)
                    .putExtra(VirtualDataEthService.EXTRA_P2P_GW,
                            intent.getStringExtra(VirtualDataEthService.EXTRA_P2P_GW))
                    .putExtra(VirtualDataEthService.EXTRA_P2P_IFACE,
                            intent.getStringExtra(VirtualDataEthService.EXTRA_P2P_IFACE))
                    .putExtra(VirtualDataEthService.EXTRA_BT_ADDR,
                            intent.getStringExtra(VirtualDataEthService.EXTRA_BT_ADDR))
                    .putExtra(VirtualDataEthService.EXTRA_REQUEST_ID,
                            intent.getStringExtra(VirtualDataEthService.EXTRA_REQUEST_ID));
            deliverControlIntent(context, gw);
            return;
        }
        if (VirtualDataEthService.ACTION_REFRESH_NOTIF.equals(action)) {
            if (VirtualDataEthService.isServiceRunning()) {
                deliverControlIntent(context, new Intent(context, VirtualDataEthService.class)
                        .setAction(VirtualDataEthService.ACTION_REFRESH_NOTIF));
            }
            return;
        }
        if (VirtualDataEthService.ACTION_START.equals(action)) {
            String btAddr = intent.getStringExtra(VirtualDataEthService.EXTRA_BT_ADDR);
            String[] dns = intent.getStringArrayExtra(VirtualDataEthService.EXTRA_DNS);
            int mtu = intent.getIntExtra(VirtualDataEthService.EXTRA_MTU, 1400);
            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED) {
                VirtualDataEthService.startEthService(context, btAddr, dns, mtu);
            } else {
                Log.i(TAG, "BLUETOOTH_CONNECT missing; waiting for foreground toggle");
            }
        }
    }

    private static void deliverControlIntent(Context context, Intent serviceIntent) {
        try {
            context.startService(serviceIntent);
        } catch (Throwable error) {
            Log.w(TAG, "Could not deliver " + serviceIntent.getAction()
                    + " to " + serviceIntent.getComponent(), error);
        }
    }
}

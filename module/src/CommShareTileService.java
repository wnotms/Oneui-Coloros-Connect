package local.tabs9.opluscompat;

import android.Manifest;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;
import java.lang.ref.WeakReference;

/**
 * One UI Quick Settings tile for toggling OPPO Communication Sharing (5G Network Sharing)
 * directly when a paired OPPO/OnePlus phone is connected.
 */
public final class CommShareTileService extends TileService {
    private static final String TAG = "TabS9VDataEth";
    private static final String PKG_PADCONNECT = "com.oplus.padconnect";
    private static final String PERM_CONNECTIVITY = "com.oplus.permission.safe.CONNECTIVITY";

    static final String ACTION_VCOMM_STATE = "local.tabs9.opluscompat.ACTION_VCOMM_STATE";
    static final String ACTION_VCOMM_TOGGLE = "local.tabs9.opluscompat.ACTION_VCOMM_TOGGLE";
    static final String ACTION_VCOMM_SYNC_REQ = "local.tabs9.opluscompat.ACTION_VCOMM_SYNC_REQ";

    static final String EXTRA_OAF_CONNECTED = "oaf_connected";
    static final String EXTRA_READY = "ready";
    static final String EXTRA_SHARING = "sharing";
    static final String EXTRA_P2P = "p2p";
    static final String EXTRA_ENABLE = "enable";

    private static final String LABEL_TITLE = "\u901a\u4fe1\u5171\u4eab";
    private static final String SUB_DISCONNECTED = "\u672a\u8fde\u63a5\u624b\u673a";
    private static final String SUB_PEER_DISABLED = "\u624b\u673a\u672a\u5f00\u542f\u5171\u4eab";
    private static final String SUB_READY = "\u5df2\u8fde\u63a5";
    private static final String SUB_SHARING = "\u7f51\u7edc\u5171\u4eab\u4e2d";
    private static final String SUB_SHARING_P2P = "\u9ad8\u901f\u7f51\u7edc\u5171\u4eab";
    private static final String SUB_CONNECTING = "\u6b63\u5728\u5f00\u542f...";

    private static volatile boolean sOafConnected;
    private static volatile boolean sReady;
    private static volatile boolean sSharing;
    private static volatile boolean sP2p;
    private static volatile boolean sHasStateFromBridge;
    private static volatile WeakReference<CommShareTileService> sListeningRef = new WeakReference<>(null);

    static void updateState(Context context, boolean oafConnected, boolean ready,
                            boolean sharing, boolean p2p) {
        sOafConnected = oafConnected;
        sReady = ready;
        sSharing = sharing;
        sP2p = p2p;
        sHasStateFromBridge = true;
        notifyServiceStateChanged(context);
    }

    static void notifyServiceStateChanged(Context context) {
        CommShareTileService active = sListeningRef.get();
        if (active != null) {
            active.refreshTile();
        }
        if (context != null) {
            try {
                TileService.requestListeningState(
                        context.getApplicationContext(),
                        new ComponentName(context.getApplicationContext(), CommShareTileService.class));
            } catch (Throwable error) {
                Log.w(TAG, "requestListeningState failed", error);
            }
        }
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        sListeningRef = new WeakReference<>(this);
        refreshTile();
        requestBridgeStateSync();
    }

    @Override
    public void onStopListening() {
        CommShareTileService current = sListeningRef.get();
        if (current == this) {
            sListeningRef = new WeakReference<>(null);
        }
        super.onStopListening();
    }

    @Override
    public void onClick() {
        super.onClick();
        boolean currentlySharing = sSharing || VirtualDataEthService.isServiceRunning();
        if (!sReady && !currentlySharing) {
            requestBridgeStateSync();
            refreshTile();
            return;
        }
        boolean targetEnable = !currentlySharing;
        if (targetEnable && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            Intent perm = new Intent(this, VirtualDataPermissionActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(
                    this, 0, perm,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pi);
            return;
        }
        sSharing = targetEnable;
        Tile tile = getQsTile();
        if (tile != null) {
            tile.setLabel(LABEL_TITLE);
            if (targetEnable) {
                tile.setState(Tile.STATE_ACTIVE);
                tile.setSubtitle(SUB_CONNECTING);
            } else {
                tile.setState(Tile.STATE_INACTIVE);
                tile.setSubtitle(SUB_READY);
            }
            tile.updateTile();
        }
        Intent toggle = new Intent(ACTION_VCOMM_TOGGLE)
                .setPackage(PKG_PADCONNECT)
                .putExtra(EXTRA_ENABLE, targetEnable);
        sendBroadcast(toggle, PERM_CONNECTIVITY);
        Log.i(TAG, "CommShareTileService clicked -> targetEnable=" + targetEnable);
    }

    static void sendBridgeSyncRequest(Context context) {
        if (context == null) return;
        try {
            Intent sync = new Intent(ACTION_VCOMM_SYNC_REQ)
                    .setPackage(PKG_PADCONNECT)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            context.sendBroadcast(sync, PERM_CONNECTIVITY);
        } catch (Throwable error) {
            Log.w(TAG, "Could not request VirtualCommBridge state sync", error);
        }
    }

    private void requestBridgeStateSync() {
        sendBridgeSyncRequest(this);
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean serviceRunning = VirtualDataEthService.isServiceRunning();
        boolean sharing = sHasStateFromBridge ? (sSharing || serviceRunning) : serviceRunning;
        tile.setLabel(LABEL_TITLE);
        if (sharing) {
            tile.setState(Tile.STATE_ACTIVE);
            tile.setSubtitle(sP2p ? SUB_SHARING_P2P : SUB_SHARING);
        } else if (sReady) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setSubtitle(SUB_READY);
        } else {
            tile.setState(Tile.STATE_UNAVAILABLE);
            tile.setSubtitle(sOafConnected ? SUB_PEER_DISABLED : SUB_DISCONNECTED);
        }
        tile.updateTile();
    }
}

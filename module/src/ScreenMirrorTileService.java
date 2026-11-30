package local.tabs9.opluscompat;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;
import java.lang.ref.WeakReference;

/**
 * One UI Quick Settings tile for toggling OPPO Phone Screen Mirroring directly when a paired
 * OPPO/OnePlus phone is connected.
 */
public final class ScreenMirrorTileService extends TileService {
    private static final String TAG = "TabS9MirrorTile";
    private static final String PKG_PADCONNECT = "com.oplus.padconnect";
    private static final String PERM_CONNECTIVITY = "com.oplus.permission.safe.CONNECTIVITY";

    static final String ACTION_MIRROR_STATE = "local.tabs9.opluscompat.ACTION_MIRROR_STATE";
    static final String ACTION_MIRROR_TOGGLE = "local.tabs9.opluscompat.ACTION_MIRROR_TOGGLE";
    static final String ACTION_MIRROR_SYNC_REQ = "local.tabs9.opluscompat.ACTION_MIRROR_SYNC_REQ";

    static final String EXTRA_CONNECTED = "connected";
    static final String EXTRA_MIRRORING = "mirroring";
    static final String EXTRA_CAST_STATE = "cast_state";
    static final String EXTRA_PEER_ID = "mirror_peer_id";
    static final String EXTRA_PEER_NAME = "peer_name";
    static final String EXTRA_ENABLE = "enable";

    private static final String LABEL_TITLE = "\u624b\u673a\u6295\u5c4f";
    private static final String SUB_DISCONNECTED = "\u672a\u8fde\u63a5\u624b\u673a";
    private static final String SUB_READY = "\u5df2\u8fde\u63a5";
    private static final String SUB_STARTING = "\u6b63\u5728\u6295\u5c4f...";
    private static final String SUB_MIRRORING = "\u6295\u5c4f\u4e2d";

    private static volatile boolean sConnected;
    private static volatile boolean sMirroring;
    private static volatile int sCastState;
    private static volatile String sPeerId = "";
    private static volatile String sPeerName = "";
    private static volatile WeakReference<ScreenMirrorTileService> sListeningRef = new WeakReference<>(null);

    static void updateState(Context context, boolean connected, boolean mirroring,
                            int castState, String peerName, String peerId) {
        String id = peerId == null ? "" : peerId;
        String name = peerName == null ? "" : peerName;
        if (sConnected == connected && sMirroring == mirroring && sCastState == castState
                && id.equals(sPeerId) && name.equals(sPeerName)) return;
        sPeerId = id;
        sConnected = connected;
        sMirroring = mirroring;
        sCastState = castState;
        sPeerName = name;
        notifyServiceStateChanged(context);
    }

    static void notifyServiceStateChanged(Context context) {
        ScreenMirrorTileService active = sListeningRef.get();
        if (active != null) {
            active.refreshTile();
        }
        if (context != null) {
            try {
                TileService.requestListeningState(
                        context.getApplicationContext(),
                        new ComponentName(context.getApplicationContext(), ScreenMirrorTileService.class));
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
        ScreenMirrorTileService current = sListeningRef.get();
        if (current == this) {
            sListeningRef = new WeakReference<>(null);
        }
        super.onStopListening();
    }

    @Override
    public void onClick() {
        super.onClick();
        boolean currentlyMirroring = sMirroring || sCastState == 1 || sCastState == 2;
        if (!sConnected && !currentlyMirroring) {
            requestBridgeStateSync();
            refreshTile();
            return;
        }
        if (currentlyMirroring) {
            toggle(false, sPeerId);
            return;
        }
        String expected = sPeerId;
        Runnable start = () -> {
            if (!sConnected || expected.isEmpty() || !expected.equals(sPeerId)
                    || sMirroring || sCastState == 1 || sCastState == 2) {
                requestBridgeStateSync();
                return;
            }
            toggle(true, expected);
        };
        if (isLocked()) unlockAndRun(start);
        else start.run();
    }

    private void toggle(boolean targetEnable, String peerId) {
        sMirroring = targetEnable;
        sCastState = targetEnable ? 1 : 0;

        Tile tile = getQsTile();
        if (tile != null) {
            tile.setLabel(LABEL_TITLE);
            if (targetEnable) {
                tile.setState(Tile.STATE_ACTIVE);
                tile.setSubtitle(SUB_STARTING);
            } else {
                tile.setState(Tile.STATE_INACTIVE);
                tile.setSubtitle(sPeerName.isEmpty() ? SUB_READY : sPeerName);
            }
            tile.updateTile();
        }

        Intent toggle = new Intent(ACTION_MIRROR_TOGGLE)
                .setPackage(PKG_PADCONNECT)
                .putExtra(EXTRA_ENABLE, targetEnable)
                .putExtra(EXTRA_PEER_ID, peerId);
        sendBroadcast(toggle, PERM_CONNECTIVITY);
        Log.i(TAG, "ScreenMirrorTileService clicked -> targetEnable=" + targetEnable);

        if (targetEnable) {
            collapseShadeSilently();
        }
    }

    private void collapseShadeSilently() {
        try {
            Intent collapse = new Intent(this, MirrorCollapseActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            PendingIntent pi = PendingIntent.getActivity(
                    this, 1, collapse,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pi);
        } catch (Throwable error) {
            Log.w(TAG, "Could not collapse Quick Settings shade", error);
        }
    }

    private void requestBridgeStateSync() {
        try {
            Intent sync = new Intent(ACTION_MIRROR_SYNC_REQ).setPackage(PKG_PADCONNECT);
            sendBroadcast(sync, PERM_CONNECTIVITY);
        } catch (Throwable error) {
            Log.w(TAG, "Could not request ScreenMirrorBridge state sync", error);
        }
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean mirroring = sMirroring || sCastState == 1 || sCastState == 2;
        tile.setLabel(LABEL_TITLE);
        if (mirroring) {
            tile.setState(Tile.STATE_ACTIVE);
            tile.setSubtitle(sCastState == 1 ? SUB_STARTING : SUB_MIRRORING);
        } else if (sConnected) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setSubtitle(sPeerName.isEmpty() ? SUB_READY : sPeerName);
        } else {
            tile.setState(Tile.STATE_UNAVAILABLE);
            tile.setSubtitle(SUB_DISCONNECTED);
        }
        tile.updateTile();
    }
}

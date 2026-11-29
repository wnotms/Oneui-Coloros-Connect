package local.tabs9.opluscompat;

import android.app.Activity;
import android.os.Bundle;

/**
 * Zero-display trampoline activity used solely with TileService.startActivityAndCollapse()
 * so tapping the Screen Mirroring Quick Settings tile collapses the One UI shade cleanly.
 */
public final class MirrorCollapseActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0);
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);
        finish();
    }
}

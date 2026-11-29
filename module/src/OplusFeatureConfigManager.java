package com.oplus.content;

import android.content.res.Configuration;
import android.content.res.Resources;

/** App-side queries for ColorOS features on a Samsung tablet. */
public final class OplusFeatureConfigManager {
    private static final OplusFeatureConfigManager INSTANCE = new OplusFeatureConfigManager();

    public static OplusFeatureConfigManager getInstance() {
        return INSTANCE;
    }

    public boolean hasFeature(String name) {
        Configuration config = Resources.getSystem().getConfiguration();
        return config.smallestScreenWidthDp >= 600
                && ("oplus.hardware.type.tablet".equals(name)
                || "oplus.software.padconnect.support".equals(name));
    }
}

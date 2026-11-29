package com.oplus.miragewindow;

import java.util.Collections;
import java.util.List;

/** The Samsung window manager has no ColorOS Mirage casting sessions. */
public final class OplusMirageWindowManager {
    private static final OplusMirageWindowManager INSTANCE = new OplusMirageWindowManager();

    public static OplusMirageWindowManager getInstance() {
        return INSTANCE;
    }

    public List<?> getCastScreenStateList() {
        return Collections.emptyList();
    }
}

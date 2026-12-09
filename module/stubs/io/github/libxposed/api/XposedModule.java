package io.github.libxposed.api;

import android.content.pm.ApplicationInfo;
import java.lang.reflect.Executable;

/** ABI-exact compile-only stub for libxposed API 102 (excluded when --api jar is provided). */
public abstract class XposedModule implements XposedInterface, XposedModuleInterface {
    @Override
    public ApplicationInfo getModuleApplicationInfo() {
        return null;
    }

    @Override
    public void log(int priority, String tag, String msg) {}

    @Override
    public void log(int priority, String tag, String msg, Throwable tr) {}

    @Override
    public HookBuilder hook(Executable origin) {
        return null;
    }

    @Override
    public HookBuilder hookClassInitializer(Class<?> origin) {
        return null;
    }
}

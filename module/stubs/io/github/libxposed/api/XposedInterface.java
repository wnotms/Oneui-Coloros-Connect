package io.github.libxposed.api;

import android.content.pm.ApplicationInfo;
import java.lang.reflect.Executable;

/** ABI-exact compile-only stub for libxposed API 102 XposedInterface. */
public interface XposedInterface {
    interface Chain {
        Object getThisObject();
        Object getArg(int index);
        Object[] getArgs();
        Object proceed() throws Throwable;
        Object proceed(Object[] args) throws Throwable;
    }

    interface Hooker {
        Object intercept(Chain chain) throws Throwable;
    }

    interface HookHandle {}

    interface HookBuilder {
        HookHandle intercept(Hooker hooker);
    }

    ApplicationInfo getModuleApplicationInfo();
    void log(int priority, String tag, String msg);
    void log(int priority, String tag, String msg, Throwable tr);
    HookBuilder hook(Executable origin);
    HookBuilder hookClassInitializer(Class<?> origin);
}

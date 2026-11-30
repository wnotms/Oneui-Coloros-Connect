package io.github.libxposed.api;

import android.content.pm.ApplicationInfo;
import java.lang.reflect.Constructor;
import java.lang.reflect.Member;
import java.lang.reflect.Method;

/** Minimal compile-only stub for libxposed API 102 (excluded when --api jar is provided). */
public abstract class XposedModule {
    public interface PackageLoadedParam {
        String getPackageName();
        ClassLoader getDefaultClassLoader();
    }

    public interface Chain {
        Object getThisObject();
        Object getArg(int index);
        Object[] getArgs();
        Object proceed() throws Throwable;
        Object proceed(Object[] args) throws Throwable;
    }

    public interface Hooker {
        Object intercept(Chain chain) throws Throwable;
    }

    public interface HookBuilder {
        Object intercept(Hooker hooker);
    }

    public void onPackageLoaded(PackageLoadedParam param) {}

    public ApplicationInfo getModuleApplicationInfo() {
        return null;
    }

    public void log(int priority, String tag, String msg) {}

    public void log(int priority, String tag, String msg, Throwable tr) {}

    public HookBuilder hook(Method method) {
        return null;
    }

    public HookBuilder hook(Constructor<?> constructor) {
        return null;
    }

    public HookBuilder hook(Member member) {
        return null;
    }

    public HookBuilder hookClassInitializer(Class<?> clazz) {
        return null;
    }
}

package io.github.libxposed.api;

/** ABI-exact compile-only stub for libxposed API 102 XposedModuleInterface. */
public interface XposedModuleInterface {
    interface PackageLoadedParam {
        String getPackageName();
        ClassLoader getDefaultClassLoader();
    }

    default void onPackageLoaded(PackageLoadedParam param) {}
}

package local.tabs9.opluscompat;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.util.Log;
import dalvik.system.BaseDexClassLoader;
import java.io.File;
import java.lang.reflect.Method;
import java.util.Collections;

/** Loads PadConnect's original ODMF JNI libraries from the companion APK on One UI. */
final class OdmfCompat {
    private static final String TAG = "TabS9Oplus";
    private static final String MODULE_PKG = "local.tabs9.opluscompat";
    private static final String STOCK_LIBRARY_DIR = "/system_ext/lib64/oplusex/com.oplus.odmf/";

    void install(LinkerCompat module, ClassLoader loader, String nativeDir)
            throws ReflectiveOperationException {
        Class.forName("com.oplus.odmf.OdmfListener", false, loader);
        Method addNativePath = BaseDexClassLoader.class.getDeclaredMethod("addNativePath", java.util.Collection.class);
        addNativePath.invoke(loader, Collections.singletonList(nativeDir));
        Method load = Runtime.class.getDeclaredMethod("load0", Class.class, String.class);
        module.hook(load).intercept(chain -> {
            Class<?> owner = (Class<?>) chain.getArg(0);
            String original = (String) chain.getArg(1);
            if (owner == null || owner.getClassLoader() != loader || original == null
                    || !original.startsWith(STOCK_LIBRARY_DIR)) return chain.proceed();
            String ownerName = owner.getName();
            if (!ownerName.startsWith("com.oplus.odmf.") && !ownerName.startsWith("com.oplus.ortc.")) {
                return chain.proceed();
            }
            String library = original.substring(STOCK_LIBRARY_DIR.length());
            if (!"libortc_so.oplus.so".equals(library) && !"libsoundtouch.oplus.so".equals(library)
                    && !"libsoundtouch_jni.oplus.so".equals(library)) return chain.proceed();
            File replacement = new File(nativeDir, library);
            if (!replacement.isFile()) {
                String currentDir = resolveCurrentNativeDir();
                if (currentDir != null) {
                    File updated = new File(currentDir, library);
                    if (updated.isFile()) {
                        try {
                            addNativePath.invoke(loader, Collections.singletonList(currentDir));
                        } catch (Throwable ignored) {}
                        replacement = updated;
                    }
                }
            }
            if (!replacement.isFile()) return chain.proceed();
            Object result = chain.proceed(new Object[] {owner, replacement.getAbsolutePath()});
            Log.i(TAG, "Loaded original ODMF library " + library);
            return result;
        });
        Log.i(TAG, "Installed the PadConnect ODMF library adapter");
    }

    private static String resolveCurrentNativeDir() {
        try {
            Context ctx = CompatSupport.currentApplication();
            if (ctx == null) return null;
            ApplicationInfo info = ctx.getPackageManager().getApplicationInfo(MODULE_PKG, 0);
            return info != null ? info.nativeLibraryDir : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}

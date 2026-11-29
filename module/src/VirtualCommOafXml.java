package local.tabs9.opluscompat;

import android.util.Log;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * Injects the VirtualComm OAF consumer profile (urn="app:virtualcomm:1.0", channel 8001)
 * into PadConnect's AccessoryServicesLocation XML in both com.heytap.accessory and
 * com.oplus.padconnect so AccessoryFramework routes VirtualCommAgent to the phone's
 * com.oplus.subsys provider without modifying any stock APK.
 */
final class VirtualCommOafXml {
    private static final String TAG = "TabS9Oplus";
    private static final String PAD_PKG = "com.oplus.padconnect";
    private static final String URN = "app:virtualcomm:1.0";
    private static final String PROFILE_SNIPPET =
            "\n    <consumer\n"
            + "        urn=\"" + URN + "\"\n"
            + "        name=\"virtualcommservice\"\n"
            + "        impl=\"local.tabs9.opluscompat.VirtualCommAgent\"\n"
            + "        connectionType=\"BT|WIFI|LAN\"\n"
            + "        limit=\"ANY\"\n"
            + "        timeout=\"10\">\n"
            + "        <channel id=\"8001\" priority=\"high\" reliability=\"disable\" />\n"
            + "    </consumer>\n";

    static void installInAccessory(LinkerCompat module, ClassLoader loader) {
        hookXmlReader(module, loader, "vh.g", "d");
        hookXmlReader(module, loader, "h4.g", "d");
    }

    static void installInPadConnect(LinkerCompat module, ClassLoader loader) {
        hookXmlReader(module, loader, "com.heytap.accessory.utils.ServiceXmlReader", "readXml");
    }

    private static void hookXmlReader(LinkerCompat module, ClassLoader loader,
                                      String className, String methodName) {
        try {
            Class<?> reader = Class.forName(className, false, loader);
            Method read = reader.getDeclaredMethod(methodName, String.class);
            module.hook(read).intercept(chain -> {
                byte[][] result = (byte[][]) chain.proceed();
                if (!PAD_PKG.equals(chain.getArg(0)) || result == null || result.length == 0) {
                    return result;
                }
                return injectIntoFirstProfile(result, className + "." + methodName);
            });
            Log.i(TAG, "Hooked OAF XML reader " + className + "." + methodName);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not hook OAF XML reader " + className + "." + methodName, error);
        }
    }

    private static byte[][] injectIntoFirstProfile(byte[][] xmlList, String source) {
        for (int i = 0; i < xmlList.length; i++) {
            byte[] raw = xmlList[i];
            if (raw == null || raw.length == 0) continue;
            String text = new String(raw, StandardCharsets.UTF_8);
            if (text.contains(URN)) {
                return xmlList;
            }
            int closeIdx = text.lastIndexOf("</profiles>");
            if (closeIdx < 0) continue;
            String patched = text.substring(0, closeIdx) + PROFILE_SNIPPET + text.substring(closeIdx);
            byte[][] copy = xmlList.clone();
            copy[i] = patched.getBytes(StandardCharsets.UTF_8);
            Log.i(TAG, "Injected VirtualComm OAF consumer profile via " + source);
            return copy;
        }
        return xmlList;
    }
}

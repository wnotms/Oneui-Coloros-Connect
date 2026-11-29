package local.tabs9.opluscompat;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Binder;
import android.util.Base64;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.Arrays;

/** Supplies the original ColorOS trust anchor for the stock PadConnect client on One UI. */
final class PadConnectCertificate {
    private static final String PACKAGE = "com.oplus.padconnect";
    private static final long STOCK_VERSION = 15010008L;
    private static final byte[] COLOROS_PLATFORM = Base64.decode(
            "/Jja5jrTlibIxn++g/Lwb3STKpzRRrks7PxqBHqQQ4Y=", Base64.NO_WRAP);

    void install(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> auth = Class.forName("sp.f", false, loader);
        Class<?> certificates = Class.forName("e.b", false, loader);
        Field context = auth.getField("a");
        Method check = auth.getDeclaredMethod("a", String.class, int.class, int.class, String.class);
        Method lookup = certificates.getDeclaredMethod("b", Context.class, String.class);
        Method digest = certificates.getDeclaredMethod("a", byte[].class);
        ThreadLocal<String> stockCertificate = new ThreadLocal<>();

        module.hook(lookup).intercept(chain -> {
            String stockDigest = stockCertificate.get();
            String[] original = (String[]) chain.proceed();
            if (stockDigest == null || !"android".equals(chain.getArg(1))) return original;
            String[] trusted = Arrays.copyOf(original, original.length + 1);
            trusted[original.length] = stockDigest;
            return trusted;
        });
        module.hook(check).intercept(chain -> {
            int uid = (int) chain.getArg(1);
            int pid = (int) chain.getArg(2);
            if (!PACKAGE.equals(chain.getArg(0)) || uid != Binder.getCallingUid()
                    || pid != Binder.getCallingPid() || pid <= 0) return chain.proceed();

            Context appContext = (Context) context.get(chain.getThisObject());
            PackageInfo pad;
            try {
                pad = appContext.getPackageManager().getPackageInfo(PACKAGE,
                        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
            } catch (PackageManager.NameNotFoundException error) {
                return chain.proceed();
            }
            if (pad.applicationInfo == null || pad.applicationInfo.uid != uid
                    || pad.getLongVersionCode() != STOCK_VERSION || pad.signingInfo == null) {
                return chain.proceed();
            }
            Signature[] signers = pad.signingInfo.getApkContentsSigners();
            if (signers == null || signers.length != 1) return chain.proceed();
            byte[] cert = signers[0].toByteArray();
            if (!MessageDigest.isEqual(COLOROS_PLATFORM, MessageDigest.getInstance("SHA-256").digest(cert))) {
                return chain.proceed();
            }
            String donorDigest = (String) digest.invoke(null, cert);
            if (donorDigest == null || donorDigest.isEmpty()) return chain.proceed();
            // The AccessoryFramework still evaluates its own authorization and method permissions.
            stockCertificate.set(donorDigest);
            try {
                return chain.proceed();
            } finally {
                stockCertificate.remove();
            }
        });
        module.log(Log.INFO, "TabS9Oplus", "Installed the stock PadConnect certificate adapter");
    }
}

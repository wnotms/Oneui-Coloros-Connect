package local.tabs9.opluscompat;

import android.content.ContentProviderClient;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Stabilizes OPPO account state across com.oplus.ndsf, com.heytap.accessory, and com.oplus.account
 * on Samsung One UI 7:
 * 1. Prevents AccountDBHandler from interpreting transient null/failed ContentProvider queries
 *    (when com.oplus.account is frozen/restarting) as ACCOUNT_LOGOUT, which otherwise wipes NDSF.
 * 2. Keeps an unstable ContentProviderClient reference to com.oplus.ndsf while AccessoryFramework
 *    is alive so One UI does not drop com.oplus.ndsf to adj 999 / Freecess freeze, and re-syncs
 *    listeners automatically if com.oplus.ndsf restarts.
 * 3. Self-heals HeytapAccountService (b7.a) in com.oplus.ndsf when a startup race or transient
 *    IPC miss leaves ssoid null even though com.oplus.account still holds a valid login token.
 * 4. Refreshes AccessoryFramework's AccountManager before BLE senseless advertising if cached
 *    state is logged out, preventing logged-out random BLE digests from breaking phone discovery.
 */
final class AccountStabilityCompat {
    private static final String TAG = CompatSupport.TAG;
    private static final Uri NDSF_STUB_URI = Uri.parse("content://com.oplus.ndsf.security.stubmanager");
    private static final long NDSF_RECOVERY_COOLDOWN_MS = 2500L;
    private static final long ADV_REFRESH_COOLDOWN_MS = 5000L;
    private static final long BINDER_RESYNC_DELAY_MS = 1500L;

    private final Object ndsfRecoveryLock = new Object();
    private final ThreadLocal<Boolean> inNdsfRecovery = new ThreadLocal<>();
    private long lastNdsfRecoveryMs;

    private final Object ndsfPinLock = new Object();
    private ContentProviderClient pinnedNdsfClient;
    private final AtomicReference<IBinder> watchedNdsfBinder = new AtomicReference<>();
    private final AtomicReference<Object> accountManagerRef = new AtomicReference<>();
    private volatile long lastAdvRefreshMs;
    private Handler bgHandler;

    private synchronized Handler getBgHandler() {
        if (bgHandler == null) {
            HandlerThread thread = new HandlerThread("TabS9AccountGuard");
            thread.start();
            bgHandler = new Handler(thread.getLooper());
        }
        return bgHandler;
    }

    void installInNdsf(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> innerClass = Class.forName("b7.a", false, loader);
        Class<?> serviceClass = Class.forName("b7.h", false, loader);
        Class<?> clientClass = Class.forName("z8.f", false, loader);
        Class<?> responseClass = Class.forName(
                "com.platform.usercenter.account.ams.apis.beans.AcApiResponse", false, loader);
        Class<?> tokenClass = Class.forName(
                "com.platform.usercenter.account.ams.apis.beans.AcAccountToken", false, loader);

        Field ctxField = HookLookup.findDeclaredField(innerClass, "a", Context.class, false);
        Field accessTokenField = innerClass.getDeclaredField("j");
        Field ssoidField = innerClass.getDeclaredField("k");
        Field countryField = innerClass.getDeclaredField("l");
        Field deviceIdField = innerClass.getDeclaredField("m");
        Field clientField = HookLookup.findDeclaredField(innerClass, "n", clientClass, false);
        Field lastInvalidField = innerClass.getDeclaredField("r");
        accessTokenField.setAccessible(true);
        ssoidField.setAccessible(true);
        countryField.setAccessible(true);
        deviceIdField.setAccessible(true);
        lastInvalidField.setAccessible(true);

        Method isLogin = innerClass.getDeclaredMethod("h");
        Method isReady = innerClass.getDeclaredMethod("i", boolean.class);
        Method notifyInitDone = innerClass.getDeclaredMethod("j", boolean.class);
        Method getService = HookLookup.findDeclaredMethod(serviceClass, "d", serviceClass, Context.class);
        Method notifyReady = serviceClass.getDeclaredMethod("k");
        Method getAccountToken = clientClass.getMethod("getAccountToken");
        Method isSuccess = responseClass.getMethod("isSuccess");
        Method getData = responseClass.getMethod("getData");
        Method getAccessToken = tokenClass.getMethod("getAccessToken");
        Method getSsoid = tokenClass.getMethod("getSsoid");
        Method getCountry = tokenClass.getMethod("getCountry");
        Method getDeviceId = tokenClass.getMethod("getDeviceId");

        module.hook(isLogin).intercept(chain -> {
            Object result = chain.proceed();
            if (Boolean.TRUE.equals(result) || Boolean.TRUE.equals(inNdsfRecovery.get())) {
                return result;
            }
            Object inner = chain.getThisObject();
            if (inner == null) return result;
            synchronized (ndsfRecoveryLock) {
                if (ssoidField.get(inner) != null) return Boolean.TRUE;
                long now = SystemClock.elapsedRealtime();
                if (now - lastNdsfRecoveryMs < NDSF_RECOVERY_COOLDOWN_MS) {
                    return result;
                }
                lastNdsfRecoveryMs = now;
                Object client = clientField.get(inner);
                if (client == null) return result;
                inNdsfRecovery.set(Boolean.TRUE);
                try {
                    Object resp = getAccountToken.invoke(client);
                    if (resp == null || !Boolean.TRUE.equals(isSuccess.invoke(resp))) {
                        return result;
                    }
                    Object token = getData.invoke(resp);
                    if (token == null) return result;
                    String accessToken = (String) getAccessToken.invoke(token);
                    String ssoid = (String) getSsoid.invoke(token);
                    String lastInvalid = (String) lastInvalidField.get(inner);
                    if (TextUtils.isEmpty(ssoid) || TextUtils.isEmpty(accessToken)
                            || accessToken.equals(lastInvalid)) {
                        return result;
                    }
                    accessTokenField.set(inner, accessToken);
                    ssoidField.set(inner, ssoid);
                    countryField.set(inner, getCountry.invoke(token));
                    deviceIdField.set(inner, getDeviceId.invoke(token));
                    Log.i(TAG, "Recovered NDSF HeytapAccountService session from com.oplus.account");
                    Context ctx = (Context) ctxField.get(inner);
                    getBgHandler().post(() -> {
                        inNdsfRecovery.set(Boolean.TRUE);
                        try {
                            notifyInitDone.invoke(inner, Boolean.FALSE);
                            if (ctx != null && Boolean.TRUE.equals(isReady.invoke(inner, Boolean.FALSE))) {
                                Object svc = getService.invoke(null, ctx);
                                if (svc != null) {
                                    notifyReady.invoke(svc);
                                }
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "NDSF recovery listener notify failed: " + t);
                        } finally {
                            inNdsfRecovery.remove();
                        }
                    });
                    return Boolean.TRUE;
                } catch (Throwable t) {
                    Log.w(TAG, "NDSF account recovery query failed: " + t);
                    return result;
                } finally {
                    inNdsfRecovery.remove();
                }
            }
        });

        module.log(Log.INFO, TAG, "Installed NDSF account session recovery");
    }

    void installInAccount(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> brandSdk = Class.forName("com.heytap.msp.sdk.brand.BrandEnvSdk", false, loader);
        Method checkBrandEnv = brandSdk.getDeclaredMethod("checkBrandEnv", Context.class);
        module.hook(checkBrandEnv).intercept(chain -> Boolean.FALSE);
        try {
            Class<?> deviceUtils = Class.forName("com.heytap.msp.sdk.brand.a.a", false, loader);
            Method isSupportedBrand = deviceUtils.getDeclaredMethod("f");
            if (isSupportedBrand.getReturnType() == boolean.class) {
                module.hook(isSupportedBrand).intercept(chain -> Boolean.TRUE);
            }
        } catch (ReflectiveOperationException ignored) {
        }
        module.log(Log.INFO, TAG, "Adapted com.oplus.account BrandEnvSdk check for Tab S9");
    }

    void installInAccessory(LinkerCompat module, ClassLoader loader) throws ReflectiveOperationException {
        guardAccountDbHandler(module, loader);
        pinNdsfAndWatchBinder(module, loader);
        refreshAccountBeforeSenselessAdv(module, loader);
        module.log(Log.INFO, TAG, "Installed AccessoryFramework account & BLE digest stability hooks");
    }

    private void guardAccountDbHandler(LinkerCompat module, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> dbHandlerClass = Class.forName("com.oplus.ndsf.common.a", false, loader);
        Field ctxField = HookLookup.findDeclaredField(dbHandlerClass, "a", Context.class, false);
        Method onChange = dbHandlerClass.getDeclaredMethod("onChange", boolean.class, Uri.class);

        module.hook(onChange).intercept(chain -> {
            Context ctx = (Context) ctxField.get(chain.getThisObject());
            Uri uri = (Uri) chain.getArg(1);
            if (ctx != null && uri != null) {
                Cursor cursor = null;
                try {
                    cursor = ctx.getContentResolver().query(uri, null, null, null, null);
                    if (cursor == null) {
                        Log.i(TAG, "Ignored transient null AccountDBHandler query for " + uri);
                        return null;
                    }
                } catch (Throwable t) {
                    Log.i(TAG, "Ignored transient AccountDBHandler query error for " + uri + ": " + t);
                    return null;
                } finally {
                    if (cursor != null) {
                        try {
                            cursor.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            return chain.proceed();
        });
    }

    private void pinNdsfAndWatchBinder(LinkerCompat module, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> proxyClass = Class.forName("com.oplus.ndsf.client.AccountProxy", false, loader);
        Field proxyCtxField = HookLookup.findDeclaredField(proxyClass, "a", Context.class, false);
        Method getUtil = proxyClass.getDeclaredMethod("a");

        Class<?> acctManagerClass = Class.forName("i9.h", false, loader);
        Method refreshAccount = HookLookup.findDeclaredMethod(acctManagerClass, "G", null, boolean.class);

        module.hook(getUtil).intercept(chain -> {
            Object proxy = chain.getThisObject();
            Context ctx = proxy != null ? (Context) proxyCtxField.get(proxy) : null;
            Object util = chain.proceed();
            if (ctx != null) {
                ensureNdsfPinned(ctx);
            }
            if (util instanceof IInterface) {
                watchNdsfBinder(((IInterface) util).asBinder(), proxy, getUtil, refreshAccount);
            }
            return util;
        });
    }

    private void ensureNdsfPinned(Context ctx) {
        synchronized (ndsfPinLock) {
            if (pinnedNdsfClient != null) return;
            try {
                pinnedNdsfClient = ctx.getApplicationContext().getContentResolver()
                        .acquireUnstableContentProviderClient(NDSF_STUB_URI);
                if (pinnedNdsfClient != null) {
                    Log.i(TAG, "Pinned com.oplus.ndsf provider client to prevent adj 999 eviction");
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to pin com.oplus.ndsf provider client: " + t);
            }
        }
    }

    private void releasePinnedNdsf() {
        synchronized (ndsfPinLock) {
            if (pinnedNdsfClient != null) {
                try {
                    pinnedNdsfClient.close();
                } catch (Throwable ignored) {
                }
                pinnedNdsfClient = null;
            }
        }
    }

    private void watchNdsfBinder(IBinder binder, Object proxy, Method getUtil, Method refreshAccount) {
        if (binder == null) return;
        IBinder previous = watchedNdsfBinder.get();
        if (previous == binder) return;
        if (!watchedNdsfBinder.compareAndSet(previous, binder)) return;
        try {
            binder.linkToDeath(() -> {
                Log.i(TAG, "com.oplus.ndsf binder died; scheduling AccountProxy listener re-sync");
                watchedNdsfBinder.compareAndSet(binder, null);
                releasePinnedNdsf();
                getBgHandler().postDelayed(() -> {
                    try {
                        getUtil.invoke(proxy);
                        Object mgr = accountManagerRef.get();
                        if (mgr != null) {
                            refreshAccount.invoke(mgr, Boolean.FALSE);
                        }
                        Log.i(TAG, "Re-synced AccountProxy and AccountManager after com.oplus.ndsf restart");
                    } catch (Throwable t) {
                        Log.w(TAG, "AccountProxy re-sync after com.oplus.ndsf restart failed: " + t);
                    }
                }, BINDER_RESYNC_DELAY_MS);
            }, 0);
        } catch (Throwable t) {
            watchedNdsfBinder.compareAndSet(binder, null);
        }
    }

    private void refreshAccountBeforeSenselessAdv(LinkerCompat module, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> senselessClass = Class.forName(
                "com.oplus.pantaconnect.connectionservice.senseless.b", false, loader);
        Class<?> acctWrapperClass = Class.forName("i9.b", false, loader);
        Class<?> acctManagerClass = Class.forName("i9.h", false, loader);

        Class<?> acctInterfaceClass = Class.forName("i9.m", false, loader);
        Method getAccount = HookLookup.findDeclaredMethod(senselessClass, "i", acctWrapperClass);
        Method startSenselessAdv = senselessClass.getDeclaredMethod("p", String.class);
        Method isAccountLogin = acctWrapperClass.getDeclaredMethod("g");
        Field implField = HookLookup.findDeclaredField(acctWrapperClass, "a", acctInterfaceClass, false);
        Method refreshAccount = HookLookup.findDeclaredMethod(acctManagerClass, "G", null, boolean.class);

        module.hook(acctManagerClass.getDeclaredConstructor()).intercept(chain -> {
            Object result = chain.proceed();
            Object mgr = chain.getThisObject();
            if (mgr != null) {
                accountManagerRef.set(mgr);
            }
            return result;
        });

        module.hook(startSenselessAdv).intercept(chain -> {
            Object senseless = chain.getThisObject();
            String reason = (String) chain.getArg(0);
            if (senseless != null && !"TabS9AccountRecovery".equals(reason)) {
                try {
                    Object acct = getAccount.invoke(senseless);
                    if (acct != null) {
                        Object impl = implField.get(acct);
                        if (acctManagerClass.isInstance(impl)) {
                            accountManagerRef.set(impl);
                            if (!Boolean.TRUE.equals(isAccountLogin.invoke(acct))) {
                                long now = SystemClock.elapsedRealtime();
                                if (now - lastAdvRefreshMs >= ADV_REFRESH_COOLDOWN_MS) {
                                    lastAdvRefreshMs = now;
                                    if (Looper.myLooper() == Looper.getMainLooper()) {
                                        getBgHandler().post(() -> {
                                            try {
                                                refreshAccount.invoke(impl, Boolean.FALSE);
                                                if (Boolean.TRUE.equals(isAccountLogin.invoke(acct))) {
                                                    Log.i(TAG, "Recovered AccountManager login state asynchronously; restarting BLE adv");
                                                    startSenselessAdv.invoke(senseless, "TabS9AccountRecovery");
                                                }
                                            } catch (Throwable t) {
                                                Log.w(TAG, "Async AccountManager refresh failed: " + t);
                                            }
                                        });
                                    } else {
                                        refreshAccount.invoke(impl, Boolean.FALSE);
                                        if (Boolean.TRUE.equals(isAccountLogin.invoke(acct))) {
                                            Log.i(TAG, "Recovered AccountManager login state before BLE senseless adv");
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Pre-adv account refresh check failed: " + t);
                }
            }
            return chain.proceed();
        });
    }
}

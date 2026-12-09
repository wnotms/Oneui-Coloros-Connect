package local.tabs9.opluscompat;

import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

/**
 * Resilient reflection lookup for obfuscated ColorOS / OEM classes.
 * Tries the preferred symbol name first, then falls back to unique signature matching.
 */
final class HookLookup {
    private static final String TAG = CompatSupport.TAG;

    private HookLookup() {}

    static Method findDeclaredMethod(Class<?> cls, String preferredName,
                                     Class<?> returnType, Class<?>... paramTypes)
            throws NoSuchMethodException {
        return findMethodImpl(cls, preferredName, returnType, paramTypes, true);
    }

    static Method findMethod(Class<?> cls, String preferredName,
                             Class<?> returnType, Class<?>... paramTypes)
            throws NoSuchMethodException {
        return findMethodImpl(cls, preferredName, returnType, paramTypes, false);
    }

    private static Method findMethodImpl(Class<?> cls, String preferredName,
                                         Class<?> returnType, Class<?>[] paramTypes, boolean declared)
            throws NoSuchMethodException {
        try {
            Method exact = declared
                    ? cls.getDeclaredMethod(preferredName, paramTypes)
                    : cls.getMethod(preferredName, paramTypes);
            if (returnType == null || exact.getReturnType() == returnType) return exact;
        } catch (NoSuchMethodException ignored) {}

        Method match = null;
        int count = 0;
        for (Method m : declared ? cls.getDeclaredMethods() : cls.getMethods()) {
            if (returnType != null && m.getReturnType() != returnType) continue;
            if (!Arrays.equals(m.getParameterTypes(), paramTypes)) continue;
            match = m;
            count++;
        }
        if (count == 1 && match != null) {
            Log.w(TAG, "HookLookup fallback matched " + cls.getName() + "." + match.getName()
                    + " (expected " + preferredName + ")");
            return match;
        }
        throw new NoSuchMethodException(cls.getName() + "." + preferredName
                + Arrays.toString(paramTypes) + " (fallback candidates=" + count + ")");
    }

    static Method findSingletonGetter(Class<?> cls, String preferredName)
            throws NoSuchMethodException {
        try {
            Method exact = cls.getDeclaredMethod(preferredName);
            if (Modifier.isStatic(exact.getModifiers()) && exact.getReturnType() == cls) return exact;
        } catch (NoSuchMethodException ignored) {}

        Method match = null;
        int count = 0;
        for (Method m : cls.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 0
                    && m.getReturnType() == cls) {
                match = m;
                count++;
            }
        }
        if (count == 1 && match != null) {
            Log.w(TAG, "HookLookup fallback matched singleton getter " + cls.getName()
                    + "." + match.getName() + " (expected " + preferredName + ")");
            return match;
        }
        throw new NoSuchMethodException(cls.getName() + "." + preferredName
                + "() singleton getter (fallback candidates=" + count + ")");
    }

    static Field findField(Class<?> cls, String preferredName, Class<?> fieldType, boolean isStatic)
            throws NoSuchFieldException {
        return findFieldImpl(cls, preferredName, fieldType, isStatic, false);
    }

    static Field findDeclaredField(Class<?> cls, String preferredName, Class<?> fieldType, boolean isStatic)
            throws NoSuchFieldException {
        return findFieldImpl(cls, preferredName, fieldType, isStatic, true);
    }

    private static Field findFieldImpl(Class<?> cls, String preferredName, Class<?> fieldType,
                                       boolean isStatic, boolean declared) throws NoSuchFieldException {
        try {
            Field exact = declared ? cls.getDeclaredField(preferredName) : cls.getField(preferredName);
            if ((fieldType == null || fieldType.isAssignableFrom(exact.getType()))
                    && Modifier.isStatic(exact.getModifiers()) == isStatic) {
                if (declared) exact.setAccessible(true);
                return exact;
            }
        } catch (NoSuchFieldException ignored) {}

        Field match = null;
        int count = 0;
        for (Field f : declared ? cls.getDeclaredFields() : cls.getFields()) {
            if (fieldType != null && !fieldType.isAssignableFrom(f.getType())) continue;
            if (Modifier.isStatic(f.getModifiers()) != isStatic) continue;
            match = f;
            count++;
        }
        if (count == 1 && match != null) {
            if (declared) match.setAccessible(true);
            Log.w(TAG, "HookLookup fallback matched field " + cls.getName() + "." + match.getName()
                    + " (expected " + preferredName + ")");
            return match;
        }
        throw new NoSuchFieldException(cls.getName() + "." + preferredName
                + " (fallback candidates=" + count + ")");
    }
}

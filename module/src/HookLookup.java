package local.tabs9.opluscompat;

import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

/**
 * Resilient reflection lookup for obfuscated ColorOS / OEM classes.
 * Always tries the known symbol name first (fast path, zero extra scanning), then
 * falls back to unique signature matching (return type + parameter types, or field
 * type + static modifier) so minor OEM APK version updates do not break hooks.
 */
final class HookLookup {
    private static final String TAG = CompatSupport.TAG;

    private HookLookup() {}

    static Method findDeclaredMethod(Class<?> cls, String preferredName,
                                     Class<?> returnType, Class<?>... paramTypes)
            throws NoSuchMethodException {
        try {
            Method exact = cls.getDeclaredMethod(preferredName, paramTypes);
            if (returnType == null || exact.getReturnType() == returnType) {
                return exact;
            }
        } catch (NoSuchMethodException ignored) {}

        Method match = null;
        int count = 0;
        for (Method m : cls.getDeclaredMethods()) {
            if (returnType != null && m.getReturnType() != returnType) continue;
            if (!Arrays.equals(m.getParameterTypes(), paramTypes)) continue;
            match = m;
            count++;
        }
        if (count == 1 && match != null) {
            Log.w(TAG, "HookLookup fallback matched declared method "
                    + cls.getName() + "." + match.getName() + " (expected " + preferredName + ")");
            return match;
        }
        throw new NoSuchMethodException(cls.getName() + "." + preferredName
                + Arrays.toString(paramTypes) + " (fallback candidates=" + count + ")");
    }

    static Method findMethod(Class<?> cls, String preferredName,
                             Class<?> returnType, Class<?>... paramTypes)
            throws NoSuchMethodException {
        try {
            Method exact = cls.getMethod(preferredName, paramTypes);
            if (returnType == null || exact.getReturnType() == returnType) {
                return exact;
            }
        } catch (NoSuchMethodException ignored) {}

        Method match = null;
        int count = 0;
        for (Method m : cls.getMethods()) {
            if (returnType != null && m.getReturnType() != returnType) continue;
            if (!Arrays.equals(m.getParameterTypes(), paramTypes)) continue;
            match = m;
            count++;
        }
        if (count == 1 && match != null) {
            Log.w(TAG, "HookLookup fallback matched method "
                    + cls.getName() + "." + match.getName() + " (expected " + preferredName + ")");
            return match;
        }
        throw new NoSuchMethodException(cls.getName() + "." + preferredName
                + Arrays.toString(paramTypes) + " (fallback candidates=" + count + ")");
    }

    static Method findSingletonGetter(Class<?> cls, String preferredName)
            throws NoSuchMethodException {
        try {
            Method exact = cls.getDeclaredMethod(preferredName);
            if (Modifier.isStatic(exact.getModifiers()) && exact.getReturnType() == cls) {
                return exact;
            }
        } catch (NoSuchMethodException ignored) {}

        Method match = null;
        int count = 0;
        for (Method m : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            if (m.getParameterCount() != 0 || m.getReturnType() != cls) continue;
            match = m;
            count++;
        }
        if (count == 1 && match != null) {
            Log.w(TAG, "HookLookup fallback matched singleton getter "
                    + cls.getName() + "." + match.getName() + " (expected " + preferredName + ")");
            return match;
        }
        throw new NoSuchMethodException(cls.getName() + "." + preferredName
                + "() singleton getter (fallback candidates=" + count + ")");
    }

    static Field findField(Class<?> cls, String preferredName, Class<?> fieldType, boolean isStatic)
            throws NoSuchFieldException {
        try {
            Field exact = cls.getField(preferredName);
            if ((fieldType == null || fieldType.isAssignableFrom(exact.getType()))
                    && Modifier.isStatic(exact.getModifiers()) == isStatic) {
                return exact;
            }
        } catch (NoSuchFieldException ignored) {}

        Field match = null;
        int count = 0;
        for (Field f : cls.getFields()) {
            if (fieldType != null && !fieldType.isAssignableFrom(f.getType())) continue;
            if (Modifier.isStatic(f.getModifiers()) != isStatic) continue;
            match = f;
            count++;
        }
        if (count == 1 && match != null) {
            Log.w(TAG, "HookLookup fallback matched field "
                    + cls.getName() + "." + match.getName() + " (expected " + preferredName + ")");
            return match;
        }
        throw new NoSuchFieldException(cls.getName() + "." + preferredName
                + " (fallback candidates=" + count + ")");
    }

    static Field findDeclaredField(Class<?> cls, String preferredName, Class<?> fieldType, boolean isStatic)
            throws NoSuchFieldException {
        try {
            Field exact = cls.getDeclaredField(preferredName);
            if ((fieldType == null || fieldType.isAssignableFrom(exact.getType()))
                    && Modifier.isStatic(exact.getModifiers()) == isStatic) {
                exact.setAccessible(true);
                return exact;
            }
        } catch (NoSuchFieldException ignored) {}

        Field match = null;
        int count = 0;
        for (Field f : cls.getDeclaredFields()) {
            if (fieldType != null && !fieldType.isAssignableFrom(f.getType())) continue;
            if (Modifier.isStatic(f.getModifiers()) != isStatic) continue;
            match = f;
            count++;
        }
        if (count == 1 && match != null) {
            match.setAccessible(true);
            Log.w(TAG, "HookLookup fallback matched declared field "
                    + cls.getName() + "." + match.getName() + " (expected " + preferredName + ")");
            return match;
        }
        throw new NoSuchFieldException(cls.getName() + "." + preferredName
                + " (fallback candidates=" + count + ")");
    }
}

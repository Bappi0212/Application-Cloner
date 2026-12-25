package top.niunaijun.blackbox.fake.device;

import android.os.Build;
import android.text.TextUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import top.niunaijun.blackbox.utils.Slog;

public final class DeviceBuildSpoofer {
    private static final String TAG = "DeviceBuildSpoofer";

    private DeviceBuildSpoofer() {
    }

    public static void apply(DeviceSpoofProfile profile) {
        if (profile == null) {
            return;
        }
        setStaticStringField(Build.class, "MANUFACTURER", profile.manufacturer);
        setStaticStringField(Build.class, "BRAND", profile.brand);
        setStaticStringField(Build.class, "MODEL", profile.model);
        setStaticStringField(Build.class, "DEVICE", profile.device);
        setStaticStringField(Build.class, "PRODUCT", profile.product);
        setStaticStringField(Build.class, "FINGERPRINT", profile.fingerprint);
        // Since Android 8 this field only ever says "unknown". It is replaced only where it
        // still carries the real serial number.
        if (!TextUtils.isEmpty(Build.SERIAL) && !Build.UNKNOWN.equals(Build.SERIAL)) {
            setStaticStringField(Build.class, "SERIAL", profile.serial);
        }

        // The build the fingerprint names, so that Build agrees with it. The Android version
        // (Build.VERSION.RELEASE, SDK_INT) is never changed: apps branch on it.
        DeviceSpoofManager.FingerprintParts parts =
                DeviceSpoofManager.FingerprintParts.parse(profile.fingerprint);
        if (parts != null) {
            setStaticStringField(Build.class, "ID", parts.id);
            setStaticStringField(Build.class, "DISPLAY", parts.id);
            setStaticStringField(Build.class, "TYPE", parts.type);
            setStaticStringField(Build.class, "TAGS", parts.tags);
            setStaticStringField(Build.VERSION.class, "INCREMENTAL", parts.incremental);
        }
    }

    private static void setStaticStringField(Class<?> owner, String fieldName, String value) {
        if (TextUtils.isEmpty(value)) {
            return;
        }
        try {
            Field field = owner.getDeclaredField(fieldName);
            field.setAccessible(true);
            try {
                field.set(null, value);
                return;
            } catch (Throwable ignored) {
            }

            Object unsafe = getUnsafe();
            if (unsafe == null) {
                throw new IllegalStateException("Unsafe unavailable for " + fieldName);
            }
            Method staticFieldBase = unsafe.getClass().getMethod("staticFieldBase", Field.class);
            Method staticFieldOffset = unsafe.getClass().getMethod("staticFieldOffset", Field.class);
            Method putObject = unsafe.getClass().getMethod("putObject", Object.class, long.class, Object.class);
            Object base = staticFieldBase.invoke(unsafe, field);
            long offset = ((Number) staticFieldOffset.invoke(unsafe, field)).longValue();
            putObject.invoke(unsafe, base, offset, value);
        } catch (Throwable e) {
            Slog.w(TAG, "Unable to spoof " + owner.getSimpleName() + "." + fieldName + ": " + e.getMessage());
        }
    }

    private static Object getUnsafe() {
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field field = unsafeClass.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return field.get(null);
        } catch (Throwable e) {
            Slog.w(TAG, "Unable to access Unsafe: " + e.getMessage());
            return null;
        }
    }
}

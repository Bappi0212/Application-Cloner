package top.niunaijun.blackbox.utils.compat;

import android.content.Intent;
import android.os.Parcelable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

import top.niunaijun.blackbox.utils.Slog;

/**
 * Guest-side half of the auto-OTP (SMS Retriever) bridge.
 *
 * <p>Google's SMS Retriever API lets an app read exactly one incoming SMS: the one whose body ends
 * with that app's own 11-character signing-certificate hash. In the sandbox the host stands in for
 * Play services — it matches an incoming SMS against a running clone's own app hash and asks the
 * engine to deliver a {@code com.google.android.gms.auth.api.phone.SMS_RETRIEVED} broadcast into
 * that one clone, in its own space. Everything stays on the device; nothing is sent to any network.
 *
 * <p>The broadcast's {@code EXTRA_STATUS} must be a
 * {@code com.google.android.gms.common.api.Status}, a Parcelable that each guest app ships its own
 * copy of (bundled with the Play-services client SDK). A {@code Status} built against the phone's
 * real Play services can fail to unmarshal inside the guest when the two SDK versions disagree, so
 * the host never sends a real {@code Status}: it sends a plain status-code int in a private extra,
 * and this helper rebuilds the {@code Status} with the guest app's <em>own</em> class loader, right
 * before the guest receiver runs, so the Parcelable always matches.
 */
public final class SmsRetrieverGuestCompat {
    private static final String TAG = "SmsRetrieverGuest";

    /** {@code SmsRetriever.SMS_RETRIEVED_ACTION} */
    public static final String ACTION_SMS_RETRIEVED =
            "com.google.android.gms.auth.api.phone.SMS_RETRIEVED";
    /** {@code SmsRetriever.EXTRA_STATUS} */
    public static final String EXTRA_STATUS =
            "com.google.android.gms.auth.api.phone.EXTRA_STATUS";
    /** {@code SmsRetriever.EXTRA_SMS_MESSAGE} */
    public static final String EXTRA_SMS_MESSAGE =
            "com.google.android.gms.auth.api.phone.EXTRA_SMS_MESSAGE";

    private static final String STATUS_CLASS = "com.google.android.gms.common.api.Status";
    /** {@code CommonStatusCodes.SUCCESS} */
    public static final int STATUS_SUCCESS = 0;
    /** {@code CommonStatusCodes.TIMEOUT} */
    public static final int STATUS_TIMEOUT = 15;

    /** Private marker extra carrying the status code; stripped before the guest receiver sees it. */
    public static final String PRIV_STATUS_CODE = "_B_|_sms_status_";

    private SmsRetrieverGuestCompat() {
    }

    /** True for one of our bridged SMS_RETRIEVED broadcasts (and nothing else). */
    public static boolean isBridgedSmsRetrieved(Intent intent) {
        return intent != null
                && ACTION_SMS_RETRIEVED.equals(intent.getAction())
                && intent.hasExtra(PRIV_STATUS_CODE);
    }

    /**
     * If {@code intent} is one of our bridged SMS_RETRIEVED broadcasts, replace the private
     * status-code marker with a real {@code Status} Parcelable built from {@code classLoader} (the
     * guest app's own class loader) and strip the marker. A no-op for every other intent, so it is
     * safe to call on the normal broadcast path.
     */
    public static void finalizeForGuest(Intent intent, ClassLoader classLoader) {
        if (!isBridgedSmsRetrieved(intent)) {
            return;
        }
        int code = intent.getIntExtra(PRIV_STATUS_CODE, STATUS_SUCCESS);
        intent.removeExtra(PRIV_STATUS_CODE);
        if (classLoader == null) {
            Slog.w(TAG, "finalizeForGuest: null classLoader; cannot build Status");
            return;
        }
        try {
            intent.setExtrasClassLoader(classLoader);
            Parcelable status = buildStatus(classLoader, code);
            if (status != null) {
                intent.putExtra(EXTRA_STATUS, status);
                Slog.d(TAG, "finalizeForGuest: attached Status code=" + code
                        + " class=" + status.getClass().getName());
            } else {
                Slog.w(TAG, "finalizeForGuest: buildStatus returned null for code=" + code);
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Could not attach Status to SMS_RETRIEVED: " + t);
        }
    }

    private static Parcelable buildStatus(ClassLoader classLoader, int code) {
        final Class<?> statusClass;
        try {
            statusClass = classLoader.loadClass(STATUS_CLASS);
        } catch (Throwable t) {
            Slog.w(TAG, "Guest app has no " + STATUS_CLASS + ": " + t.getMessage());
            return null;
        }
        // Status.RESULT_SUCCESS is a ready-made instance in every published version.
        if (code == STATUS_SUCCESS) {
            try {
                Field f = statusClass.getField("RESULT_SUCCESS");
                Object value = f.get(null);
                if (value instanceof Parcelable) {
                    Slog.d(TAG, "buildStatus: via RESULT_SUCCESS field");
                    return (Parcelable) value;
                }
            } catch (Throwable t) {
                Slog.d(TAG, "buildStatus: no RESULT_SUCCESS field (" + t + ")");
            }
        }
        try {
            Constructor<?> c = statusClass.getConstructor(int.class);
            Object value = c.newInstance(code);
            if (value instanceof Parcelable) {
                Slog.d(TAG, "buildStatus: via Status(int)");
                return (Parcelable) value;
            }
        } catch (Throwable t) {
            Slog.d(TAG, "buildStatus: no Status(int) (" + t + ")");
        }
        try {
            Constructor<?> c = statusClass.getConstructor(int.class, String.class);
            Object value = c.newInstance(code, null);
            if (value instanceof Parcelable) {
                Slog.d(TAG, "buildStatus: via Status(int,String)");
                return (Parcelable) value;
            }
        } catch (Throwable t) {
            Slog.d(TAG, "buildStatus: no Status(int,String) (" + t + ")");
        }
        // Newer Play-services ship Status(int, String, PendingIntent); some add a trailing
        // ConnectionResult. Try the common shapes with null trailing args.
        try {
            Constructor<?> c = statusClass.getConstructor(int.class, String.class, android.app.PendingIntent.class);
            Object value = c.newInstance(code, null, null);
            if (value instanceof Parcelable) {
                Slog.d(TAG, "buildStatus: via Status(int,String,PendingIntent)");
                return (Parcelable) value;
            }
        } catch (Throwable t) {
            Slog.d(TAG, "buildStatus: no Status(int,String,PendingIntent) (" + t + ")");
        }
        Slog.w(TAG, "No usable Status constructor for code " + code);
        return null;
    }
}

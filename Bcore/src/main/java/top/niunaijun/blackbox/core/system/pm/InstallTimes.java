package top.niunaijun.blackbox.core.system.pm;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.Os;

import java.io.File;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;

/**
 * When an app was installed into a space.
 *
 * The package settings do not record it, so every app used to be told that it was installed in
 * 1970, which upsets anything that counts days since installation. The time is remembered here
 * the first time it is asked for, together with the identity of the app's data directory in
 * that space. A directory with another identity means the app was removed and installed again,
 * and gets a new time. Used by the server process only.
 */
final class InstallTimes {
    private static final String PREFS_NAME = "package_install_times";

    private InstallTimes() {
    }

    /** Milliseconds since the epoch, or 0 when it cannot be told. */
    static synchronized long firstInstallTime(String packageName, int userId) {
        try {
            File dataDir = BEnvironment.getDataDir(packageName, userId);
            long identity = Os.stat(dataDir.getAbsolutePath()).st_ino;
            SharedPreferences prefs = BlackBoxCore.getContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String key = userId + "/" + packageName;
            String stored = prefs.getString(key, null);
            if (stored != null) {
                int separator = stored.indexOf(':');
                if (separator > 0 && Long.parseLong(stored.substring(0, separator)) == identity) {
                    return Long.parseLong(stored.substring(separator + 1));
                }
            }
            long now = System.currentTimeMillis();
            prefs.edit().putString(key, identity + ":" + now).apply();
            return now;
        } catch (Throwable e) {
            return 0;
        }
    }

    /** The APK a space runs is the one installed on the device, so it changes when that does. */
    static long lastUpdateTime(String apkPath, long firstInstallTime) {
        long modified = 0;
        try {
            if (apkPath != null) {
                modified = new File(apkPath).lastModified();
            }
        } catch (Throwable ignored) {
        }
        return Math.max(firstInstallTime, modified);
    }
}

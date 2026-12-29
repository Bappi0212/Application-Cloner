package top.niunaijun.blackbox.fake.device;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.telephony.TelephonyManager;
import android.text.TextUtils;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.utils.Md5Utils;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Per-space device identity.
 *
 * Every virtual user ("space") owns a device profile (model, brand, fingerprint, serial,
 * ANDROID_ID) plus telephony identifiers derived from a random seed that is created once per
 * space. Spoofing can be switched off for a whole space or for a single app inside a space; an
 * app with spoofing off sees whatever the real device reports.
 *
 * The host UI process is the only writer of the preferences; guest processes only read them, and
 * take one snapshot when the guest app is bound so that a running app never sees its device
 * change underneath it. Changes therefore apply the next time the app's process starts.
 */
public final class DeviceSpoofManager {
    private static final String TAG = "DeviceSpoofManager";
    private static final String PREFS_NAME = "DeviceSpoofProfiles";

    private static final String KEY_MANUFACTURER = "manufacturer_";
    private static final String KEY_MODEL = "model_";
    private static final String KEY_BRAND = "brand_";
    private static final String KEY_DEVICE = "device_";
    private static final String KEY_PRODUCT = "product_";
    private static final String KEY_FINGERPRINT = "fingerprint_";
    private static final String KEY_SERIAL = "serial_";
    private static final String KEY_ANDROID_ID = "android_id_";
    private static final String KEY_ENABLED = "enabled_";
    private static final String KEY_EXCLUDED_PACKAGES = "excluded_packages_";
    private static final String GENERATED_ANDROID_IDS_DIR = "device-spoof-android-ids";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /** Partitions that carry their own copy of the product and build properties. */
    private static final String[] PARTITIONS = {
            "system", "system_ext", "product", "vendor", "odm", "bootimage",
            "vendor_dlkm", "odm_dlkm", "system_dlkm"
    };

    /** What the app bound to this process sees. Null until a guest app is bound. */
    private static volatile Binding sBinding;

    private static final class Binding {
        final int userId;
        /** Null when spoofing is off for the bound app. */
        final DeviceSpoofProfile profile;
        volatile String imei;
        volatile String meid;
        volatile String subscriberSuffix;
        volatile String iccSerial;

        Binding(int userId, DeviceSpoofProfile profile) {
            this.userId = userId;
            this.profile = profile;
        }
    }

    private DeviceSpoofManager() {
    }

    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs() {
        return BlackBoxCore.getContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    // ------------------------------------------------------------------------------------------
    // Switches
    // ------------------------------------------------------------------------------------------

    /** Whether the space presents a spoofed device at all. On unless switched off. */
    public static boolean isEnabled(int userId) {
        return prefs().getBoolean(KEY_ENABLED + userId, true);
    }

    public static void setEnabled(int userId, boolean enabled) {
        prefs().edit().putBoolean(KEY_ENABLED + userId, enabled).commit();
    }

    /** Whether one app inside a space is allowed to be spoofed (it is, unless excluded). */
    public static boolean isPackageEnabled(int userId, String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return true;
        }
        Set<String> excluded = prefs().getStringSet(KEY_EXCLUDED_PACKAGES + userId, null);
        return excluded == null || !excluded.contains(packageName);
    }

    public static void setPackageEnabled(int userId, String packageName, boolean enabled) {
        if (TextUtils.isEmpty(packageName)) {
            return;
        }
        SharedPreferences prefs = prefs();
        Set<String> stored = prefs.getStringSet(KEY_EXCLUDED_PACKAGES + userId, null);
        // The set handed out by SharedPreferences must never be modified in place.
        Set<String> excluded = stored == null ? new HashSet<String>() : new HashSet<>(stored);
        boolean changed = enabled ? excluded.remove(packageName) : excluded.add(packageName);
        if (!changed) {
            return;
        }
        SharedPreferences.Editor editor = prefs.edit();
        if (excluded.isEmpty()) {
            editor.remove(KEY_EXCLUDED_PACKAGES + userId);
        } else {
            editor.putStringSet(KEY_EXCLUDED_PACKAGES + userId, excluded);
        }
        editor.commit();
    }

    /** The effective answer for one app: the space switch and the app's own switch are both on. */
    public static boolean isEnabledFor(int userId, String packageName) {
        return isEnabled(userId) && isPackageEnabled(userId, packageName);
    }

    // ------------------------------------------------------------------------------------------
    // Profiles
    // ------------------------------------------------------------------------------------------

    public static List<DeviceSpoofPreset> getPresets() {
        return DeviceSpoofPreset.all();
    }

    /**
     * The presets that have a published build for the Android release this phone runs, so that
     * the fingerprint they give agrees with the Android version apps see. All of them when no
     * preset has such a build.
     */
    public static List<DeviceSpoofPreset> getPresetsForHost() {
        int release = DeviceSpoofPreset.hostRelease();
        List<DeviceSpoofPreset> matching = new ArrayList<>();
        for (DeviceSpoofPreset preset : DeviceSpoofPreset.all()) {
            if (preset.supportsRelease(release)) {
                matching.add(preset);
            }
        }
        return matching.isEmpty() ? DeviceSpoofPreset.all() : matching;
    }

    public static boolean hasStoredProfile(int userId) {
        return prefs().contains(KEY_MODEL + userId);
    }

    public static DeviceSpoofProfile getProfile(int userId) {
        DeviceSpoofProfile defaults = getDefaultProfile(userId);
        SharedPreferences prefs = prefs();
        return new DeviceSpoofProfile(
                valueOrDefault(prefs.getString(KEY_MANUFACTURER + userId, null), defaults.manufacturer),
                valueOrDefault(prefs.getString(KEY_BRAND + userId, null), defaults.brand),
                valueOrDefault(prefs.getString(KEY_MODEL + userId, null), defaults.model),
                valueOrDefault(prefs.getString(KEY_DEVICE + userId, null), defaults.device),
                valueOrDefault(prefs.getString(KEY_PRODUCT + userId, null), defaults.product),
                valueOrDefault(prefs.getString(KEY_FINGERPRINT + userId, null), defaults.fingerprint),
                valueOrDefault(prefs.getString(KEY_SERIAL + userId, null), defaults.serial),
                validAndroidIdOrDefault(prefs.getString(KEY_ANDROID_ID + userId, null), defaults.androidId)
        );
    }

    /** The profile a space has before anything is stored for it: fixed by the space's seed. */
    public static DeviceSpoofProfile getDefaultProfile(int userId) {
        return pickPreset(userId, Collections.<String>emptySet())
                .toProfile(getDefaultSerial(userId), getOrCreateGeneratedAndroidId(userId, false));
    }

    /**
     * Stores a profile for the space if it has none yet, preferring a device model that none of
     * the other spaces uses. Call from the host UI process only.
     */
    public static DeviceSpoofProfile ensureProfile(int userId, int[] otherUserIds) {
        if (hasStoredProfile(userId)) {
            return getProfile(userId);
        }
        Set<String> takenModels = new HashSet<>();
        if (otherUserIds != null) {
            for (int other : otherUserIds) {
                if (other != userId && hasStoredProfile(other)) {
                    takenModels.add(getProfile(other).model);
                }
            }
        }
        DeviceSpoofProfile profile = pickPreset(userId, takenModels)
                .toProfile(getDefaultSerial(userId), getOrCreateGeneratedAndroidId(userId, false));
        saveProfile(userId, profile);
        return profile;
    }

    /** Stores every field of the profile as given. Blank fields fall back to the defaults. */
    public static void saveProfile(int userId, DeviceSpoofProfile profile) {
        if (profile == null) {
            return;
        }
        SharedPreferences.Editor editor = prefs().edit();
        putOrRemove(editor, KEY_MANUFACTURER + userId, profile.manufacturer);
        putOrRemove(editor, KEY_BRAND + userId, profile.brand);
        putOrRemove(editor, KEY_MODEL + userId, profile.model);
        putOrRemove(editor, KEY_DEVICE + userId, profile.device);
        putOrRemove(editor, KEY_PRODUCT + userId, profile.product);
        putOrRemove(editor, KEY_FINGERPRINT + userId, profile.fingerprint);
        putOrRemove(editor, KEY_SERIAL + userId, profile.serial);
        String androidId = profile.androidId == null ? null : profile.androidId.trim().toLowerCase(Locale.US);
        putOrRemove(editor, KEY_ANDROID_ID + userId, isValidAndroidId(androidId) ? androidId : null);
        editor.commit();
    }

    /** The real device's own model and build, with the identifiers that belong to the space. */
    public static DeviceSpoofProfile getRealDeviceProfile(int userId) {
        DeviceSpoofProfile current = getProfile(userId);
        return new DeviceSpoofProfile(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.DEVICE,
                Build.PRODUCT, Build.FINGERPRINT, current.serial, current.androidId);
    }

    /**
     * Gives the space a new random seed, and with it a new ANDROID_ID, serial, IMEI, MEID and
     * subscriber number. The device model is kept.
     */
    public static DeviceSpoofProfile regenerateIdentity(int userId) {
        getOrCreateGeneratedAndroidId(userId, true);
        prefs().edit()
                .remove(KEY_SERIAL + userId)
                .remove(KEY_ANDROID_ID + userId)
                .commit();
        return getProfile(userId);
    }

    /** Forgets the stored device model, keeping the space's identifiers and switches. */
    public static void resetToDefaults(int userId) {
        prefs().edit()
                .remove(KEY_MANUFACTURER + userId)
                .remove(KEY_BRAND + userId)
                .remove(KEY_MODEL + userId)
                .remove(KEY_DEVICE + userId)
                .remove(KEY_PRODUCT + userId)
                .remove(KEY_FINGERPRINT + userId)
                .remove(KEY_SERIAL + userId)
                .remove(KEY_ANDROID_ID + userId)
                .commit();
    }

    /** Removes everything kept for a space, so that a later space with the same id starts fresh. */
    public static void clearUser(int userId) {
        prefs().edit()
                .remove(KEY_MANUFACTURER + userId)
                .remove(KEY_BRAND + userId)
                .remove(KEY_MODEL + userId)
                .remove(KEY_DEVICE + userId)
                .remove(KEY_PRODUCT + userId)
                .remove(KEY_FINGERPRINT + userId)
                .remove(KEY_SERIAL + userId)
                .remove(KEY_ANDROID_ID + userId)
                .remove(KEY_ENABLED + userId)
                .remove(KEY_EXCLUDED_PACKAGES + userId)
                .commit();
        deleteGeneratedAndroidId(userId);
    }

    private static DeviceSpoofPreset pickPreset(int userId, Set<String> takenModels) {
        int release = DeviceSpoofPreset.hostRelease();
        List<DeviceSpoofPreset> assignable = new ArrayList<>();
        List<DeviceSpoofPreset> matching = new ArrayList<>();
        List<DeviceSpoofPreset> matchingAndFree = new ArrayList<>();
        for (DeviceSpoofPreset preset : DeviceSpoofPreset.all()) {
            if (!preset.autoAssignable) {
                continue;
            }
            assignable.add(preset);
            if (preset.supportsRelease(release)) {
                matching.add(preset);
                if (!takenModels.contains(preset.model)) {
                    matchingAndFree.add(preset);
                }
            }
        }
        List<DeviceSpoofPreset> candidates = !matchingAndFree.isEmpty() ? matchingAndFree
                : !matching.isEmpty() ? matching : assignable;
        byte[] hash = derive(userId, "preset");
        int index = (((hash[0] & 0xff) << 16) | ((hash[1] & 0xff) << 8) | (hash[2] & 0xff))
                % candidates.size();
        return candidates.get(index);
    }

    // ------------------------------------------------------------------------------------------
    // Identifiers of a space
    // ------------------------------------------------------------------------------------------

    /** A 15-digit IMEI with a valid check digit, fixed by the space's seed. */
    public static String getImei(int userId) {
        byte[] hash = derive(userId, "imei");
        StringBuilder digits = new StringBuilder("35");
        for (int i = 0; digits.length() < 14; i++) {
            digits.append((hash[i] & 0xff) % 10);
        }
        return digits.append(luhnCheckDigit(digits)).toString();
    }

    /** A 14-digit hexadecimal MEID, fixed by the space's seed. */
    public static String getMeid(int userId) {
        return "A00000" + toHex(derive(userId, "meid")).substring(0, 8).toUpperCase(Locale.US);
    }

    /**
     * A subscriber number (IMSI) that keeps the operator of the SIM that is really inserted and
     * replaces the part that identifies the subscriber. Null when no SIM operator is known, as on
     * a device without a SIM.
     */
    public static String getSubscriberId(int userId, String simOperator) {
        if (simOperator == null || !simOperator.matches("[0-9]{5,6}")) {
            return null;
        }
        return simOperator + subscriberSuffix(userId).substring(0, 15 - simOperator.length());
    }

    /** A 19-digit SIM serial number (ICCID) with a valid check digit, fixed by the space's seed. */
    public static String getIccSerial(int userId) {
        byte[] hash = derive(userId, "iccid");
        StringBuilder digits = new StringBuilder("8901");
        for (int i = 0; digits.length() < 18; i++) {
            digits.append((hash[i] & 0xff) % 10);
        }
        return digits.append(luhnCheckDigit(digits)).toString();
    }

    private static String subscriberSuffix(int userId) {
        byte[] hash = derive(userId, "imsi");
        StringBuilder digits = new StringBuilder();
        for (int i = 0; digits.length() < 10; i++) {
            digits.append((hash[i] & 0xff) % 10);
        }
        return digits.toString();
    }

    private static String getDefaultSerial(int userId) {
        return toHex(derive(userId, "serial")).substring(0, 12).toUpperCase(Locale.US);
    }

    private static int luhnCheckDigit(CharSequence payload) {
        int sum = 0;
        for (int i = 0; i < payload.length(); i++) {
            int digit = payload.charAt(payload.length() - 1 - i) - '0';
            if (i % 2 == 0) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
        }
        return (10 - sum % 10) % 10;
    }

    private static byte[] derive(int userId, String purpose) {
        String seed = getOrCreateGeneratedAndroidId(userId, false);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest(("device-spoof:" + purpose + ":" + seed)
                    .getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] alphabet = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            hex[i * 2] = alphabet[value >>> 4];
            hex[i * 2 + 1] = alphabet[value & 0x0f];
        }
        return new String(hex);
    }

    // ------------------------------------------------------------------------------------------
    // The app bound to this process
    // ------------------------------------------------------------------------------------------

    /**
     * Applies the device of {@code userId} to this process, or leaves the real device visible
     * when spoofing is off for {@code packageName}. Called once when a guest app is bound.
     */
    public static void applyToCurrentProcess(int userId, String packageName) {
        DeviceSpoofProfile profile = null;
        try {
            if (isEnabledFor(userId, packageName)) {
                profile = getProfile(userId);
            }
        } catch (Throwable e) {
            Slog.w(TAG, "Could not read the device profile of user " + userId + ": " + e.getMessage());
        }
        sBinding = new Binding(userId, profile);

        // Spoofed system properties are set in one native call, so the device build properties and
        // the "Lock SIM to Space" properties (SimLockManager) are gathered together here. A space
        // can have either, both, or neither.
        Map<String, String> properties = new LinkedHashMap<>();
        if (profile != null) {
            try {
                DeviceBuildSpoofer.apply(profile);
                properties.putAll(buildSystemProperties(profile));
            } catch (Throwable e) {
                Slog.w(TAG, "Failed to apply device spoof for user " + userId + ": " + e.getMessage());
            }
        }
        try {
            properties.putAll(SimLockManager.getSpoofedSimProperties(userId));
        } catch (Throwable e) {
            Slog.w(TAG, "Could not read SIM lock properties for user " + userId + ": " + e.getMessage());
        }

        try {
            if (properties.isEmpty()) {
                NativeCore.setSpoofedProperties(null, null);
            } else {
                NativeCore.setSpoofedProperties(
                        properties.keySet().toArray(new String[0]),
                        properties.values().toArray(new String[0]));
            }
        } catch (Throwable e) {
            Slog.w(TAG, "Could not set the spoofed system properties: " + e.getMessage());
        }
        Slog.d(TAG, "Applied spoof for " + packageName + " in user " + userId
                + " (deviceProfile=" + (profile != null) + ", props=" + properties.size() + ")");
    }

    public static void applyToCurrentProcess(int userId) {
        String packageName = null;
        try {
            packageName = BActivityThread.getAppPackageName();
        } catch (Throwable ignored) {
        }
        applyToCurrentProcess(userId, packageName);
    }

    /** The device the bound app sees, or null when it sees the real one. */
    public static DeviceSpoofProfile getActiveProfile() {
        Binding binding = currentBinding();
        return binding == null ? null : binding.profile;
    }

    private static Binding currentBinding() {
        Binding binding = sBinding;
        if (binding != null) {
            return binding;
        }
        // Not bound yet. Answer for the app this process was started for, without keeping the
        // answer: the snapshot is taken when the app is bound.
        try {
            String packageName = BActivityThread.getAppPackageName();
            if (TextUtils.isEmpty(packageName) || packageName.equals(BlackBoxCore.getHostPkg())) {
                return null;
            }
            int userId = BActivityThread.getUserId();
            return new Binding(userId, isEnabledFor(userId, packageName) ? getProfile(userId) : null);
        } catch (Throwable e) {
            return null;
        }
    }

    /** Null when the bound app sees the real ANDROID_ID. */
    public static String getAndroidIdForCurrentUser() {
        DeviceSpoofProfile profile = getActiveProfile();
        return profile == null ? null : profile.androidId;
    }

    /** Null when the bound app sees the real serial number. */
    public static String getSerialForCurrentApp() {
        DeviceSpoofProfile profile = getActiveProfile();
        return profile == null ? null : profile.serial;
    }

    /** Null when the bound app sees the real IMEI. */
    public static String getImeiForCurrentApp() {
        Binding binding = currentBinding();
        if (binding == null || binding.profile == null) {
            return null;
        }
        String imei = binding.imei;
        if (imei == null) {
            imei = getImei(binding.userId);
            binding.imei = imei;
        }
        return imei;
    }

    /** Null when the bound app sees the real MEID. */
    public static String getMeidForCurrentApp() {
        Binding binding = currentBinding();
        if (binding == null || binding.profile == null) {
            return null;
        }
        String meid = binding.meid;
        if (meid == null) {
            meid = getMeid(binding.userId);
            binding.meid = meid;
        }
        return meid;
    }

    /**
     * The subscriber number for the bound app. Check {@link #isActiveForCurrentApp()} first: null
     * here also means that no SIM is inserted.
     */
    public static String getSubscriberIdForCurrentApp() {
        Binding binding = currentBinding();
        if (binding == null || binding.profile == null) {
            return null;
        }
        String simOperator = currentSimOperator();
        if (simOperator == null) {
            return null;
        }
        String suffix = binding.subscriberSuffix;
        if (suffix == null) {
            suffix = subscriberSuffix(binding.userId);
            binding.subscriberSuffix = suffix;
        }
        return simOperator + suffix.substring(0, 15 - simOperator.length());
    }

    /**
     * The SIM serial number (ICCID) for the bound app. Check {@link #isActiveForCurrentApp()}
     * first: null here also means that no SIM is inserted.
     */
    public static String getIccSerialForCurrentApp() {
        Binding binding = currentBinding();
        if (binding == null || binding.profile == null || currentSimOperator() == null) {
            return null;
        }
        String iccSerial = binding.iccSerial;
        if (iccSerial == null) {
            iccSerial = getIccSerial(binding.userId);
            binding.iccSerial = iccSerial;
        }
        return iccSerial;
    }

    /** The operator code of the inserted SIM, which is not an identifier and is not spoofed. */
    private static String currentSimOperator() {
        try {
            TelephonyManager telephony = (TelephonyManager) BlackBoxCore.getContext()
                    .getSystemService(Context.TELEPHONY_SERVICE);
            String simOperator = telephony == null ? null : telephony.getSimOperator();
            return simOperator != null && simOperator.matches("[0-9]{5,6}") ? simOperator : null;
        } catch (Throwable e) {
            return null;
        }
    }

    public static boolean isActiveForCurrentApp() {
        return getActiveProfile() != null;
    }

    /**
     * The system properties a profile stands for. Hardware and platform properties are left
     * alone on purpose: the graphics and HAL loaders in the same process depend on them.
     */
    static Map<String, String> buildSystemProperties(DeviceSpoofProfile profile) {
        Map<String, String> properties = new LinkedHashMap<>();
        putProperty(properties, "ro.product.manufacturer", profile.manufacturer);
        putProperty(properties, "ro.product.brand", profile.brand);
        putProperty(properties, "ro.product.model", profile.model);
        putProperty(properties, "ro.product.device", profile.device);
        putProperty(properties, "ro.product.name", profile.product);
        putProperty(properties, "ro.build.product", profile.device);
        putProperty(properties, "ro.build.fingerprint", profile.fingerprint);
        putProperty(properties, "ro.serialno", profile.serial);
        putProperty(properties, "ro.boot.serialno", profile.serial);
        for (String partition : PARTITIONS) {
            String product = "ro.product." + partition + ".";
            putProperty(properties, product + "manufacturer", profile.manufacturer);
            putProperty(properties, product + "brand", profile.brand);
            putProperty(properties, product + "model", profile.model);
            putProperty(properties, product + "device", profile.device);
            putProperty(properties, product + "name", profile.product);
            putProperty(properties, "ro." + partition + ".build.fingerprint", profile.fingerprint);
        }

        FingerprintParts parts = FingerprintParts.parse(profile.fingerprint);
        if (parts != null) {
            putProperty(properties, "ro.build.id", parts.id);
            putProperty(properties, "ro.build.display.id", parts.id);
            putProperty(properties, "ro.build.version.incremental", parts.incremental);
            putProperty(properties, "ro.build.type", parts.type);
            putProperty(properties, "ro.build.tags", parts.tags);
            putProperty(properties, "ro.build.flavor", profile.product + "-" + parts.type);
            putProperty(properties, "ro.build.description", profile.product + "-" + parts.type
                    + " " + parts.release + " " + parts.id + " " + parts.incremental + " " + parts.tags);
            for (String partition : PARTITIONS) {
                String build = "ro." + partition + ".build.";
                putProperty(properties, build + "id", parts.id);
                putProperty(properties, build + "version.incremental", parts.incremental);
                putProperty(properties, build + "type", parts.type);
                putProperty(properties, build + "tags", parts.tags);
            }
        }
        return properties;
    }

    private static void putProperty(Map<String, String> properties, String name, String value) {
        if (!TextUtils.isEmpty(value)) {
            properties.put(name, value);
        }
    }

    /** The pieces of "brand/product/device:release/id/incremental:type/tags". */
    static final class FingerprintParts {
        final String release;
        final String id;
        final String incremental;
        final String type;
        final String tags;

        private FingerprintParts(String release, String id, String incremental, String type, String tags) {
            this.release = release;
            this.id = id;
            this.incremental = incremental;
            this.type = type;
            this.tags = tags;
        }

        static FingerprintParts parse(String fingerprint) {
            if (TextUtils.isEmpty(fingerprint)) {
                return null;
            }
            int first = fingerprint.indexOf(':');
            int last = fingerprint.lastIndexOf(':');
            if (first <= 0 || last <= first) {
                return null;
            }
            String[] build = fingerprint.substring(first + 1, last).split("/");
            String[] variant = fingerprint.substring(last + 1).split("/");
            if (build.length != 3 || variant.length != 2) {
                return null;
            }
            for (String part : new String[]{build[0], build[1], build[2], variant[0], variant[1]}) {
                if (TextUtils.isEmpty(part)) {
                    return null;
                }
            }
            return new FingerprintParts(build[0], build[1], build[2], variant[0], variant[1]);
        }
    }

    // ------------------------------------------------------------------------------------------
    // The seed of a space
    // ------------------------------------------------------------------------------------------

    public static boolean isValidAndroidId(String value) {
        return !TextUtils.isEmpty(value) && value.matches("(?i)[0-9a-f]{16}");
    }

    /** A fresh random ANDROID_ID, for the profile editor. */
    public static String newRandomAndroidId() {
        return generateRandomAndroidId();
    }

    /**
     * The random value created once per space. It is the space's default ANDROID_ID and the
     * seed of its other identifiers. With {@code replace} a new value is written.
     */
    private static synchronized String getOrCreateGeneratedAndroidId(int userId, boolean replace) {
        File directory = new File(BlackBoxCore.getContext().getFilesDir(), GENERATED_ANDROID_IDS_DIR);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            Slog.w(TAG, "Could not create Android ID storage directory; using stable fallback");
            return stableFallbackAndroidId(userId);
        }

        File idFile = new File(directory, "user-" + userId + ".id");
        File lockFile = new File(directory, "user-" + userId + ".lock");
        try (RandomAccessFile lockAccess = new RandomAccessFile(lockFile, "rw");
             FileChannel channel = lockAccess.getChannel();
             FileLock ignored = channel.lock()) {
            if (!replace) {
                String storedId = readGeneratedAndroidId(idFile);
                if (isValidAndroidId(storedId)) {
                    return storedId;
                }
            }

            String generatedId = generateRandomAndroidId();
            AtomicFile atomicFile = new AtomicFile(idFile);
            FileOutputStream output = atomicFile.startWrite();
            try {
                output.write(generatedId.getBytes(StandardCharsets.US_ASCII));
                atomicFile.finishWrite(output);
            } catch (IOException e) {
                atomicFile.failWrite(output);
                throw e;
            }
            return generatedId;
        } catch (IOException e) {
            Slog.w(TAG, "Could not persist generated Android ID; using stable fallback", e);
            return stableFallbackAndroidId(userId);
        }
    }

    private static synchronized void deleteGeneratedAndroidId(int userId) {
        File directory = new File(BlackBoxCore.getContext().getFilesDir(), GENERATED_ANDROID_IDS_DIR);
        new AtomicFile(new File(directory, "user-" + userId + ".id")).delete();
        File lockFile = new File(directory, "user-" + userId + ".lock");
        if (lockFile.exists() && !lockFile.delete()) {
            Slog.w(TAG, "Could not delete " + lockFile);
        }
    }

    private static String readGeneratedAndroidId(File idFile) throws IOException {
        if (!idFile.isFile() || idFile.length() != 16) {
            return null;
        }
        byte[] bytes = new byte[16];
        try (RandomAccessFile input = new RandomAccessFile(idFile, "r")) {
            input.readFully(bytes);
            return new String(bytes, StandardCharsets.US_ASCII).toLowerCase(Locale.US);
        }
    }

    private static String generateRandomAndroidId() {
        byte[] bytes = new byte[8];
        SECURE_RANDOM.nextBytes(bytes);
        return toHex(bytes);
    }

    private static String stableFallbackAndroidId(int userId) {
        String hash = Md5Utils.md5("blackbox_android_id_fallback_" + BlackBoxCore.getHostPkg() + "_" + userId);
        return TextUtils.isEmpty(hash) ? "0f0f0f0f0f0f0f0f" : hash.substring(0, 16).toLowerCase(Locale.US);
    }

    private static String valueOrDefault(String value, String fallback) {
        return TextUtils.isEmpty(value) ? fallback : value;
    }

    private static String validAndroidIdOrDefault(String value, String fallback) {
        return isValidAndroidId(value) ? value.toLowerCase(Locale.US) : fallback;
    }

    private static void putOrRemove(SharedPreferences.Editor editor, String key, String value) {
        String trimmed = value == null ? null : value.trim();
        if (TextUtils.isEmpty(trimmed)) {
            editor.remove(key);
        } else {
            editor.putString(key, trimmed);
        }
    }
}

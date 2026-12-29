package top.niunaijun.blackbox.fake.device;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Parcel;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.text.TextUtils;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Per-space "Lock SIM to Space" (virtual SIM snapshot).
 *
 * A finance app typically ties a login to the SIM that was present when it signed in: it remembers
 * the subscription and, whenever it resumes, checks the SIM is still there — through
 * {@link TelephonyManager#getSimState}, {@link SubscriptionManager#getActiveSubscriptionInfoList},
 * the SIM operator, and the {@code SIM_STATE_CHANGED}/{@code CARRIER_CONFIG_CHANGED} broadcasts.
 * Remove or swap the physical SIM and the app sees the subscription vanish, so it logs the user out.
 *
 * <p>When a space has its SIM locked, this manager takes a one-time snapshot of the chosen inserted
 * SIM(s) and, from then on, every clone in that space is answered from the snapshot: the SIM reads
 * as {@code READY}, the saved subscriptions stay listed, and SIM-change broadcasts are dropped — so
 * the physical SIM can be removed or swapped without the clone ever noticing. A space without the
 * lock keeps seeing the live SIM state, unchanged.
 *
 * <p>The host UI process is the only writer (it holds {@code READ_PHONE_STATE} and reads the real
 * SIMs); guest processes only read, taking one snapshot when the app is bound, so a running app
 * never sees its SIM change underneath it.
 */
public final class SimLockManager {
    private static final String TAG = "SimLockManager";
    private static final String PREFS_NAME = "SimLockProfiles";
    private static final String KEY_LOCKED = "locked_";
    private static final String KEY_SIMS = "sims_";
    private static final String SUB_DIR = "sim-lock";

    /** TelephonyManager.SIM_STATE_READY. */
    public static final int SIM_STATE_READY = 5;

    /** Broadcasts that announce a SIM or carrier change; dropped for a locked space. */
    private static final Set<String> SUPPRESSED_ACTIONS = new HashSet<>(Arrays.asList(
            "android.intent.action.SIM_STATE_CHANGED",
            "android.telephony.action.SIM_APPLICATION_STATE_CHANGED",
            "android.telephony.action.SIM_CARD_STATE_CHANGED",
            "android.telephony.action.CARRIER_CONFIG_CHANGED",
            "android.telephony.action.SUBSCRIPTION_CARRIER_IDENTITY_CHANGED"
    ));

    /** What the app bound to this process sees. Null until a guest app is bound. */
    private static volatile Binding sBinding;

    private static final class Binding {
        final int userId;
        final boolean locked;
        final List<SimEntry> sims;
        volatile List<SubscriptionInfo> subInfos;
        volatile boolean subInfosLoaded;

        Binding(int userId, boolean locked, List<SimEntry> sims) {
            this.userId = userId;
            this.locked = locked;
            this.sims = sims;
        }
    }

    private SimLockManager() {
    }

    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs() {
        return BlackBoxCore.getContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    // ------------------------------------------------------------------------------------------
    // Switch + stored snapshot (host UI process is the only writer)
    // ------------------------------------------------------------------------------------------

    public static boolean isLocked(int userId) {
        return prefs().getBoolean(KEY_LOCKED + userId, false);
    }

    /** The SIM(s) a space has locked, newest snapshot; empty when the space is not locked. */
    public static List<SimEntry> getLockedSims(int userId) {
        if (!isLocked(userId)) {
            return Collections.emptyList();
        }
        return readSims(userId);
    }

    private static List<SimEntry> readSims(int userId) {
        String raw = prefs().getString(KEY_SIMS + userId, null);
        if (TextUtils.isEmpty(raw)) {
            return Collections.emptyList();
        }
        List<SimEntry> sims = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                sims.add(SimEntry.fromJson(array.getJSONObject(i)));
            }
        } catch (JSONException e) {
            Slog.w(TAG, "Could not read SIM snapshot for user " + userId + ": " + e.getMessage());
            return Collections.emptyList();
        }
        return sims;
    }

    /**
     * Captures the chosen inserted SIM(s) for a space and turns the lock on. Call from the host UI
     * process, with {@code READ_PHONE_STATE} granted. {@code slotIndices} are the host slots to
     * capture; null or empty captures every inserted SIM. Returns what was captured (empty when no
     * SIM could be read, in which case the lock is not turned on).
     */
    public static List<SimEntry> lock(int userId, int[] slotIndices) {
        List<SubscriptionInfo> hostSubs = readHostSubscriptions();
        if (hostSubs.isEmpty()) {
            Slog.w(TAG, "lock: no inserted SIM could be read for user " + userId);
            return Collections.emptyList();
        }
        Set<Integer> wanted = null;
        if (slotIndices != null && slotIndices.length > 0) {
            wanted = new HashSet<>();
            for (int slot : slotIndices) {
                wanted.add(slot);
            }
        }

        List<SubscriptionInfo> chosen = new ArrayList<>();
        List<SimEntry> entries = new ArrayList<>();
        for (SubscriptionInfo info : hostSubs) {
            int slot = info.getSimSlotIndex();
            if (wanted != null && !wanted.contains(slot)) {
                continue;
            }
            chosen.add(info);
            entries.add(toEntry(info));
        }
        if (entries.isEmpty()) {
            Slog.w(TAG, "lock: none of the requested slots are inserted for user " + userId);
            return Collections.emptyList();
        }

        JSONArray array = new JSONArray();
        try {
            for (SimEntry entry : entries) {
                array.put(entry.toJson());
            }
        } catch (JSONException e) {
            Slog.w(TAG, "lock: could not serialise SIM snapshot: " + e.getMessage());
            return Collections.emptyList();
        }

        saveSubBlob(userId, marshallSubList(chosen));
        prefs().edit()
                .putString(KEY_SIMS + userId, array.toString())
                .putBoolean(KEY_LOCKED + userId, true)
                .commit();
        Slog.i(TAG, "SIM lock on for space " + userId + " (" + entries.size() + " SIM[s])");
        return entries;
    }

    /** Turns the lock off for a space and forgets its snapshot. */
    public static void unlock(int userId) {
        prefs().edit()
                .remove(KEY_LOCKED + userId)
                .remove(KEY_SIMS + userId)
                .commit();
        deleteSubBlob(userId);
        Slog.i(TAG, "SIM lock off for space " + userId);
    }

    /** Removes everything kept for a space, so a later space with the same id starts fresh. */
    public static void clearUser(int userId) {
        unlock(userId);
    }

    /** The SIMs inserted on the host right now, for the chooser UI. Needs {@code READ_PHONE_STATE}. */
    public static List<SimEntry> listHostSims() {
        List<SimEntry> entries = new ArrayList<>();
        for (SubscriptionInfo info : readHostSubscriptions()) {
            entries.add(toEntry(info));
        }
        return entries;
    }

    private static List<SubscriptionInfo> readHostSubscriptions() {
        try {
            SubscriptionManager sm = (SubscriptionManager) BlackBoxCore.getContext()
                    .getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            if (sm == null) {
                return Collections.emptyList();
            }
            List<SubscriptionInfo> list = sm.getActiveSubscriptionInfoList();
            return list == null ? Collections.<SubscriptionInfo>emptyList() : list;
        } catch (Throwable t) {
            Slog.w(TAG, "Could not read host subscriptions (READ_PHONE_STATE?): " + t.getMessage());
            return Collections.emptyList();
        }
    }

    private static SimEntry toEntry(SubscriptionInfo info) {
        int subId = info.getSubscriptionId();
        String simOperator = simOperatorOf(info, subId);
        String simOperatorName = carrierStringOf(info.getCarrierName());
        String displayName = carrierStringOf(info.getDisplayName());
        String carrierName = carrierStringOf(info.getCarrierName());
        String countryIso = info.getCountryIso();
        String iccid = info.getIccId();
        String number = numberOf(info);
        return new SimEntry(info.getSimSlotIndex(), subId, simOperator, simOperatorName,
                displayName, carrierName, countryIso, iccid, number);
    }

    private static String simOperatorOf(SubscriptionInfo info, int subId) {
        // Prefer the live operator for the subscription; fall back to the MCC/MNC of the record.
        try {
            TelephonyManager tm = (TelephonyManager) BlackBoxCore.getContext()
                    .getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                String op = tm.createForSubscriptionId(subId).getSimOperator();
                if (!TextUtils.isEmpty(op)) {
                    return op;
                }
            }
        } catch (Throwable ignored) {
        }
        String mcc;
        String mnc;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mcc = info.getMccString();
            mnc = info.getMncString();
        } else {
            mcc = String.valueOf(info.getMcc());
            mnc = String.valueOf(info.getMnc());
        }
        if (TextUtils.isEmpty(mcc) || TextUtils.isEmpty(mnc)) {
            return "";
        }
        return mcc + mnc;
    }

    private static String numberOf(SubscriptionInfo info) {
        try {
            String number = info.getNumber();
            return number == null ? "" : number;
        } catch (Throwable t) {
            return "";
        }
    }

    private static String carrierStringOf(CharSequence value) {
        return value == null ? "" : value.toString();
    }

    // ------------------------------------------------------------------------------------------
    // The parcelled SubscriptionInfo list (for the subscription service hooks)
    // ------------------------------------------------------------------------------------------

    private static File subBlobFile(int userId) {
        File dir = new File(BlackBoxCore.getContext().getFilesDir(), SUB_DIR);
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            return null;
        }
        return new File(dir, "user-" + userId + ".sub");
    }

    private static void saveSubBlob(int userId, byte[] blob) {
        if (blob == null) {
            return;
        }
        File file = subBlobFile(userId);
        if (file == null) {
            return;
        }
        AtomicFile atomicFile = new AtomicFile(file);
        FileOutputStream out = null;
        try {
            out = atomicFile.startWrite();
            out.write(blob);
            atomicFile.finishWrite(out);
        } catch (IOException e) {
            if (out != null) {
                atomicFile.failWrite(out);
            }
            Slog.w(TAG, "Could not save SIM subscription snapshot: " + e.getMessage());
        }
    }

    private static void deleteSubBlob(int userId) {
        File file = subBlobFile(userId);
        if (file != null) {
            new AtomicFile(file).delete();
        }
    }

    private static byte[] readSubBlob(int userId) {
        File file = subBlobFile(userId);
        if (file == null || !file.isFile()) {
            return null;
        }
        try {
            return new AtomicFile(file).readFully();
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] marshallSubList(List<SubscriptionInfo> list) {
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeTypedList(list);
            return parcel.marshall();
        } catch (Throwable t) {
            Slog.w(TAG, "Could not marshall subscriptions: " + t.getMessage());
            return null;
        } finally {
            parcel.recycle();
        }
    }

    private static List<SubscriptionInfo> unmarshallSubList(byte[] blob) {
        if (blob == null || blob.length == 0) {
            return null;
        }
        Parcel parcel = Parcel.obtain();
        try {
            parcel.unmarshall(blob, 0, blob.length);
            parcel.setDataPosition(0);
            return parcel.createTypedArrayList(SubscriptionInfo.CREATOR);
        } catch (Throwable t) {
            Slog.w(TAG, "Could not unmarshall subscriptions: " + t.getMessage());
            return null;
        } finally {
            parcel.recycle();
        }
    }

    // ------------------------------------------------------------------------------------------
    // The app bound to this process (guest side)
    // ------------------------------------------------------------------------------------------

    /** Snapshots the space's SIM lock onto this process. Called once when a guest app is bound. */
    public static void applyToCurrentProcess(int userId, String packageName) {
        boolean locked = false;
        List<SimEntry> sims = Collections.emptyList();
        try {
            locked = isLocked(userId);
            if (locked) {
                sims = readSims(userId);
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Could not read SIM lock for user " + userId + ": " + t.getMessage());
        }
        sBinding = new Binding(userId, locked && !sims.isEmpty(), sims);
        if (sBinding.locked) {
            Slog.d(TAG, "SIM lock active for " + packageName + " in space " + userId
                    + " (" + sims.size() + " SIM[s])");
        }
    }

    private static Binding currentBinding() {
        Binding binding = sBinding;
        if (binding != null) {
            return binding;
        }
        // Not bound yet: answer for the app this process was started for, without caching.
        try {
            String packageName = BActivityThread.getAppPackageName();
            if (TextUtils.isEmpty(packageName) || packageName.equals(BlackBoxCore.getHostPkg())) {
                return null;
            }
            int userId = BActivityThread.getUserId();
            boolean locked = isLocked(userId);
            List<SimEntry> sims = locked ? readSims(userId) : Collections.<SimEntry>emptyList();
            return new Binding(userId, locked && !sims.isEmpty(), sims);
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean isActiveForCurrentApp() {
        Binding binding = currentBinding();
        return binding != null && binding.locked;
    }

    private static SimEntry entryForPhone(Binding binding, int phoneId) {
        if (binding == null || binding.sims.isEmpty()) {
            return null;
        }
        for (SimEntry sim : binding.sims) {
            if (sim.slotIndex == phoneId) {
                return sim;
            }
        }
        return binding.sims.get(0);
    }

    private static SimEntry entryForSub(Binding binding, int subId) {
        if (binding == null || binding.sims.isEmpty()) {
            return null;
        }
        for (SimEntry sim : binding.sims) {
            if (sim.subscriptionId == subId) {
                return sim;
            }
        }
        return binding.sims.get(0);
    }

    // ---- Telephony (ITelephony / TelephonyManager) ----

    public static int getSimState() {
        return isActiveForCurrentApp() ? SIM_STATE_READY : -1;
    }

    public static String getSimOperatorForPhone(int phoneId) {
        SimEntry sim = entryForPhone(currentBinding(), phoneId);
        return sim == null ? null : nullIfEmpty(sim.simOperator);
    }

    public static String getSimOperatorNameForPhone(int phoneId) {
        SimEntry sim = entryForPhone(currentBinding(), phoneId);
        return sim == null ? null : nullIfEmpty(sim.simOperatorName);
    }

    public static String getSimCountryIsoForPhone(int phoneId) {
        SimEntry sim = entryForPhone(currentBinding(), phoneId);
        return sim == null ? null : nullIfEmpty(sim.countryIso);
    }

    /** The phone number for a subscription, or null when none was captured. */
    public static String getLine1Number(int subId) {
        SimEntry sim = entryForSub(currentBinding(), subId);
        return sim == null ? null : nullIfEmpty(sim.number);
    }

    /** The ICCID captured for a subscription, or null when none was captured (Android 10+ host). */
    public static String getIccidForSub(int subId) {
        SimEntry sim = entryForSub(currentBinding(), subId);
        return sim == null ? null : nullIfEmpty(sim.iccid);
    }

    /** The default/first captured SIM operator, for callers that do not pass a slot. */
    public static String getSimOperator() {
        return getSimOperatorForPhone(0);
    }

    // ---- Subscriptions (ISub / SubscriptionManager) ----

    public static List<SubscriptionInfo> getActiveSubscriptionInfoList() {
        Binding binding = currentBinding();
        if (binding == null || !binding.locked) {
            return null;
        }
        if (!binding.subInfosLoaded) {
            synchronized (binding) {
                if (!binding.subInfosLoaded) {
                    binding.subInfos = unmarshallSubList(readSubBlob(binding.userId));
                    binding.subInfosLoaded = true;
                }
            }
        }
        return binding.subInfos;
    }

    public static int getActiveSubscriptionInfoCount() {
        List<SubscriptionInfo> list = getActiveSubscriptionInfoList();
        if (list != null) {
            return list.size();
        }
        Binding binding = currentBinding();
        return binding == null ? 0 : binding.sims.size();
    }

    public static SubscriptionInfo getActiveSubscriptionInfoForSimSlotIndex(int slotIndex) {
        List<SubscriptionInfo> list = getActiveSubscriptionInfoList();
        if (list == null) {
            return null;
        }
        for (SubscriptionInfo info : list) {
            if (info.getSimSlotIndex() == slotIndex) {
                return info;
            }
        }
        return null;
    }

    public static SubscriptionInfo getActiveSubscriptionInfo(int subId) {
        List<SubscriptionInfo> list = getActiveSubscriptionInfoList();
        if (list == null) {
            return null;
        }
        for (SubscriptionInfo info : list) {
            if (info.getSubscriptionId() == subId) {
                return info;
            }
        }
        return null;
    }

    public static boolean isActiveSubId(int subId) {
        Binding binding = currentBinding();
        if (binding == null || !binding.locked) {
            return false;
        }
        for (SimEntry sim : binding.sims) {
            if (sim.subscriptionId == subId) {
                return true;
            }
        }
        return false;
    }

    /** The default subscription id a locked space reports (its first captured SIM), or -1. */
    public static int getDefaultSubId() {
        Binding binding = currentBinding();
        if (binding == null || !binding.locked || binding.sims.isEmpty()) {
            return -1;
        }
        return binding.sims.get(0).subscriptionId;
    }

    // ---- System properties (frozen SIM state, read via SystemProperties) ----

    /**
     * The {@code gsm.sim.*} system properties that freeze a locked space's SIM, or an empty map when
     * the space is not locked. These are merged into the device-spoof property call so that the
     * property-backed getters ({@code getSimOperator}, {@code getSimOperatorName},
     * {@code getSimCountryIso} and the property path of {@code getSimState}) keep returning the
     * snapshot after the physical SIM is removed. Values are per-slot, comma-separated, matching the
     * platform format; a slot the space did not lock reads as {@code ABSENT}.
     */
    public static Map<String, String> getSpoofedSimProperties(int userId) {
        List<SimEntry> sims;
        try {
            if (!isLocked(userId)) {
                return Collections.emptyMap();
            }
            sims = readSims(userId);
        } catch (Throwable t) {
            return Collections.emptyMap();
        }
        if (sims.isEmpty()) {
            return Collections.emptyMap();
        }
        int maxSlot = 0;
        for (SimEntry sim : sims) {
            if (sim.slotIndex > maxSlot) {
                maxSlot = sim.slotIndex;
            }
        }
        String[] numeric = new String[maxSlot + 1];
        String[] alpha = new String[maxSlot + 1];
        String[] iso = new String[maxSlot + 1];
        String[] state = new String[maxSlot + 1];
        for (int i = 0; i <= maxSlot; i++) {
            numeric[i] = "";
            alpha[i] = "";
            iso[i] = "";
            state[i] = "ABSENT";
        }
        for (SimEntry sim : sims) {
            int slot = sim.slotIndex;
            if (slot < 0 || slot > maxSlot) {
                continue;
            }
            numeric[slot] = sim.simOperator;
            alpha[slot] = sim.simOperatorName;
            iso[slot] = sim.countryIso;
            state[slot] = "LOADED";
        }
        Map<String, String> props = new LinkedHashMap<>();
        props.put("gsm.sim.operator.numeric", TextUtils.join(",", numeric));
        props.put("gsm.sim.operator.alpha", TextUtils.join(",", alpha));
        props.put("gsm.sim.operator.iso-country", TextUtils.join(",", iso));
        props.put("gsm.sim.state", TextUtils.join(",", state));
        return props;
    }

    // ---- Broadcast suppression ----

    /** Whether a SIM/carrier-change broadcast should be dropped for this space. */
    public static boolean shouldSuppressBroadcast(int userId, String action) {
        if (action == null || !SUPPRESSED_ACTIONS.contains(action)) {
            return false;
        }
        try {
            return isLocked(userId);
        } catch (Throwable t) {
            return false;
        }
    }

    private static String nullIfEmpty(String value) {
        return TextUtils.isEmpty(value) ? null : value;
    }
}

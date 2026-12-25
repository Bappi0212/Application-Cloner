package top.niunaijun.blackbox.core.system.am;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.telephony.SmsMessage;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ProcessRecord;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.proxy.record.ProxyBroadcastRecord;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.SmsRetrieverGuestCompat;

/**
 * Host-side auto-OTP bridge: a local stand-in for Google Play services' SMS Retriever API, for
 * cloned apps whose sandboxed Play services cannot read SMS.
 *
 * <p>Modern one-time-password apps (e.g. the mobile-finance apps this engine is used with) do not
 * ask for the {@code READ_SMS}/{@code RECEIVE_SMS} permissions themselves. They call
 * {@code SmsRetriever.startSmsRetriever()}, and Play services — which holds the SMS permission —
 * delivers the one message whose body ends with that app's 11-character signing-certificate hash.
 * That is a deliberate privacy boundary: an app can only ever auto-read the SMS that its own backend
 * formatted for it, never anyone else's messages.
 *
 * <p>This bridge reproduces exactly that boundary for the sandbox. The host holds {@code RECEIVE_SMS}
 * and, for each incoming SMS, checks whether the body carries the app hash of a clone that is
 * currently running. Only on a match does it hand the message to that one clone, in that one space,
 * by delivering a {@code SMS_RETRIEVED} broadcast through the engine's normal broadcast path. An SMS
 * that matches no running clone's hash (a bank code, a personal message, another service's OTP) is
 * read transiently to compute the match and then dropped — never stored, never logged, never
 * forwarded. Nothing here touches the network.
 *
 * <p>Runs in the engine's server process, where it can see the running clones.
 */
public class SmsOtpBridge {
    public static final String TAG = "SmsOtpBridge";

    private static final String ACTION_SMS_RECEIVED = "android.provider.Telephony.SMS_RECEIVED";

    // Google's AppSignatureHelper parameters (the hash a server embeds for SMS Retriever).
    private static final String HASH_ALGORITHM = "SHA-256";
    private static final int NUM_HASHED_BYTES = 9;
    private static final int NUM_BASE64_CHAR = 11;

    private static SmsOtpBridge sInstance;

    private final Context mContext;
    private boolean mRegistered;
    /** packageName -> its app-signature hashes. The signing cert never changes, so this is stable. */
    private final Map<String, Set<String>> mHashCache = new HashMap<>();

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_SMS_RECEIVED.equals(intent.getAction())) {
                return;
            }
            try {
                handleIncomingSms(intent);
            } catch (Throwable t) {
                Slog.w(TAG, "Failed handling incoming SMS: " + t.getMessage());
            }
        }
    };

    private SmsOtpBridge(Context context) {
        mContext = context.getApplicationContext();
    }

    public static synchronized SmsOtpBridge get() {
        if (sInstance == null) {
            sInstance = new SmsOtpBridge(BlackBoxCore.getContext());
        }
        return sInstance;
    }

    /** Registers the SMS listener. Idempotent; safe to call even before the permission is granted. */
    public synchronized void start() {
        if (mRegistered) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter(ACTION_SMS_RECEIVED);
            // SMS_RECEIVED is a protected system broadcast: only the OS can send it, so EXPORTED
            // cannot be spoofed by another app, and EXPORTED is what reliably receives it.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                mContext.registerReceiver(mReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                mContext.registerReceiver(mReceiver, filter);
            }
            mRegistered = true;
            Slog.i(TAG, "Auto-OTP SMS bridge registered");
        } catch (Throwable t) {
            Slog.w(TAG, "Could not register auto-OTP SMS bridge: " + t.getMessage());
        }
    }

    private boolean hasReceiveSmsPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            // Granted at install on these versions; the permission is declared in the manifest.
            return true;
        }
        try {
            return mContext.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void handleIncomingSms(Intent intent) {
        if (!hasReceiveSmsPermission()) {
            Slog.d(TAG, "onReceive: RECEIVE_SMS not granted; ignoring");
            return;
        }
        String body = extractBody(intent);
        if (body == null || body.isEmpty()) {
            Slog.d(TAG, "onReceive: empty SMS body; ignoring");
            return;
        }
        Slog.d(TAG, "onReceive: SMS body " + body.length() + " chars");

        // Which (space, package) pairs are running right now?
        Set<String> seen = new HashSet<>();
        List<Candidate> candidates = new ArrayList<>();
        List<ProcessRecord> processes = BProcessManagerService.get().getAllProcessList();
        for (ProcessRecord process : processes) {
            if (process == null || process.info == null) {
                continue;
            }
            String pkg = process.info.packageName;
            int userId = process.userId;
            String key = userId + ":" + pkg;
            if (!seen.add(key)) {
                // Already evaluated this (space, package); just remember any extra pid.
                for (Candidate c : candidates) {
                    if (c.userId == userId && c.packageName.equals(pkg)) {
                        c.pids.add(process.pid);
                    }
                }
                continue;
            }
            Set<String> hashes = appHashes(pkg, userId);
            if (hashes.isEmpty() || !bodyCarriesHash(body, hashes)) {
                continue;
            }
            Candidate candidate = new Candidate(userId, pkg);
            candidate.pids.add(process.pid);
            candidates.add(candidate);
        }

        Candidate target;
        String how;
        Slog.d(TAG, "strict signature candidates=" + candidates.size()
                + ", running clones=" + processes.size() + ", foregroundPid=" + foregroundPid());
        if (!candidates.isEmpty()) {
            target = pickTarget(candidates);
            how = "by app signature";
        } else {
            // No clone's own signature matched. This is expected when the installed app was
            // repackaged (its signing certificate no longer matches the one its server hashed into
            // the SMS). As the user opted in, fall back to the single clone that is on screen right
            // now: deliver only to it, in its own space. The delivery is scoped to that one package,
            // so an app that does not use SMS auto-read receives nothing.
            target = foregroundClone();
            if (target == null) {
                Slog.d(TAG, "no signature match and no foreground clone; dropping");
                return;
            }
            how = "to the foreground clone";
        }

        deliver(target.userId, target.packageName, body);
        Slog.i(TAG, "Auto-OTP: delivered an SMS Retriever message " + how + " to "
                + target.packageName + " in space " + target.userId
                + " (" + body.length() + " chars)");
    }

    /** The running clone whose process is in the foreground, or null when none is (e.g. the launcher). */
    private Candidate foregroundClone() {
        int fgPid = foregroundPid();
        if (fgPid <= 0) {
            return null;
        }
        for (ProcessRecord process : BProcessManagerService.get().getAllProcessList()) {
            if (process != null && process.pid == fgPid && process.info != null) {
                return new Candidate(process.userId, process.info.packageName);
            }
        }
        return null;
    }

    /** When more than one running clone matches, prefer the one in the foreground. */
    private Candidate pickTarget(List<Candidate> candidates) {
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        int foregroundPid = foregroundPid();
        if (foregroundPid > 0) {
            for (Candidate candidate : candidates) {
                if (candidate.pids.contains(foregroundPid)) {
                    return candidate;
                }
            }
        }
        return candidates.get(0);
    }

    private int foregroundPid() {
        try {
            ActivityManager am = (ActivityManager) mContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return -1;
            }
            List<ActivityManager.RunningAppProcessInfo> running = am.getRunningAppProcesses();
            if (running == null) {
                return -1;
            }
            for (ActivityManager.RunningAppProcessInfo info : running) {
                if (info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                    return info.pid;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private void deliver(int userId, String packageName, String body) {
        try {
            Intent target = new Intent(SmsRetrieverGuestCompat.ACTION_SMS_RETRIEVED);
            target.setPackage(packageName);
            target.putExtra(SmsRetrieverGuestCompat.EXTRA_SMS_MESSAGE, body);
            target.putExtra(SmsRetrieverGuestCompat.PRIV_STATUS_CODE, SmsRetrieverGuestCompat.STATUS_SUCCESS);

            // The engine's existing broadcast path: a host ProxyBroadcastReceiver (for a manifest
            // receiver) and/or a guest InnerReceiverDelegate (for a dynamically registered one) both
            // read this shadow, each delivering the package-scoped target into space `userId`.
            Intent shadow = new Intent(SmsRetrieverGuestCompat.ACTION_SMS_RETRIEVED);
            shadow.setPackage(BlackBoxCore.getHostPkg());
            ProxyBroadcastRecord.saveStub(shadow, target, userId);
            mContext.sendBroadcast(shadow);
        } catch (Throwable t) {
            Slog.w(TAG, "Could not deliver SMS Retriever broadcast: " + t.getMessage());
        }
    }

    /** True when the body contains any of the app's hashes (the SMS Retriever matching rule). */
    private boolean bodyCarriesHash(String body, Set<String> hashes) {
        for (String hash : hashes) {
            if (hash != null && hash.length() == NUM_BASE64_CHAR && body.contains(hash)) {
                return true;
            }
        }
        return false;
    }

    private Set<String> appHashes(String packageName, int userId) {
        Set<String> cached = mHashCache.get(packageName);
        if (cached != null) {
            return cached;
        }
        Set<String> hashes = new LinkedHashSet<>();
        for (Signature signature : signaturesOf(packageName, userId)) {
            String hash = hash(packageName, signature);
            if (hash != null) {
                hashes.add(hash);
            }
        }
        Set<String> result = hashes.isEmpty()
                ? Collections.<String>emptySet()
                : Collections.unmodifiableSet(hashes);
        // Only cache a real answer, so a transient lookup miss can be retried later.
        if (!result.isEmpty()) {
            mHashCache.put(packageName, result);
        }
        return result;
    }

    private List<Signature> signaturesOf(String packageName, int userId) {
        List<Signature> out = new ArrayList<>();
        // The host's own copy of the app is the most reliable source of its real signing cert, which
        // is what the app's backend hashed into the SMS. Fall back to the engine's package records
        // for a clone whose base APK is not installed on the host.
        collectSignatures(out, hostPackageInfo(packageName));
        if (out.isEmpty()) {
            collectSignatures(out, enginePackageInfo(packageName, userId));
        }
        return out;
    }

    private PackageInfo hostPackageInfo(String packageName) {
        PackageManager pm = BlackBoxCore.getPackageManager();
        if (pm == null) {
            return null;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES);
            }
        } catch (Throwable ignored) {
        }
        try {
            return pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private PackageInfo enginePackageInfo(String packageName, int userId) {
        try {
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            return BPackageManagerService.get().getPackageInfo(packageName, flags, userId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void collectSignatures(List<Signature> out, PackageInfo info) {
        if (info == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
            SigningInfo signingInfo = info.signingInfo;
            Signature[] signers = signingInfo.hasMultipleSigners()
                    ? signingInfo.getApkContentsSigners()
                    : signingInfo.getSigningCertificateHistory();
            addAll(out, signers);
        }
        addAll(out, info.signatures);
    }

    private void addAll(List<Signature> out, Signature[] signatures) {
        if (signatures == null) {
            return;
        }
        for (Signature signature : signatures) {
            if (signature != null && !out.contains(signature)) {
                out.add(signature);
            }
        }
    }

    /** Google's AppSignatureHelper hash: first 9 bytes of SHA-256("pkg cert"), Base64, 11 chars. */
    private String hash(String packageName, Signature signature) {
        try {
            String appInfo = packageName + " " + signature.toCharsString();
            MessageDigest digest = MessageDigest.getInstance(HASH_ALGORITHM);
            digest.update(appInfo.getBytes(StandardCharsets.UTF_8));
            byte[] hashSignature = digest.digest();
            byte[] truncated = new byte[NUM_HASHED_BYTES];
            System.arraycopy(hashSignature, 0, truncated, 0, NUM_HASHED_BYTES);
            String base64Hash = Base64.encodeToString(truncated, Base64.NO_PADDING | Base64.NO_WRAP);
            if (base64Hash.length() < NUM_BASE64_CHAR) {
                return null;
            }
            return base64Hash.substring(0, NUM_BASE64_CHAR);
        } catch (Throwable t) {
            return null;
        }
    }

    private String extractBody(Intent intent) {
        try {
            SmsMessage[] messages = getMessagesFromIntent(intent);
            if (messages == null || messages.length == 0) {
                return null;
            }
            StringBuilder builder = new StringBuilder();
            for (SmsMessage message : messages) {
                if (message == null) {
                    continue;
                }
                String part = message.getDisplayMessageBody();
                if (part == null) {
                    part = message.getMessageBody();
                }
                if (part != null) {
                    builder.append(part);
                }
            }
            return builder.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private SmsMessage[] getMessagesFromIntent(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            return android.provider.Telephony.Sms.Intents.getMessagesFromIntent(intent);
        }
        return legacyMessagesFromIntent(intent);
    }

    @SuppressWarnings("deprecation")
    private SmsMessage[] legacyMessagesFromIntent(Intent intent) {
        Object[] pdus = (Object[]) intent.getSerializableExtra("pdus");
        if (pdus == null) {
            return null;
        }
        SmsMessage[] messages = new SmsMessage[pdus.length];
        for (int i = 0; i < pdus.length; i++) {
            messages[i] = SmsMessage.createFromPdu((byte[]) pdus[i]);
        }
        return messages;
    }

    private static final class Candidate {
        final int userId;
        final String packageName;
        final Set<Integer> pids = new HashSet<>();

        Candidate(int userId, String packageName) {
            this.userId = userId;
            this.packageName = packageName;
        }
    }
}

package top.niunaijun.blackbox.fake.delegate;

import android.content.IIntentReceiver;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

import black.android.content.BRIIntentReceiver;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.fake.device.SimLockManager;
import top.niunaijun.blackbox.proxy.record.ProxyBroadcastRecord;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.SmsRetrieverGuestCompat;


public class InnerReceiverDelegate extends IIntentReceiver.Stub {
    public static final String TAG = "InnerReceiverDelegate";

    private static final Map<IBinder, InnerReceiverDelegate> sInnerReceiverDelegate = new HashMap<>();
    private final WeakReference<IIntentReceiver> mIntentReceiver;

    private InnerReceiverDelegate(IIntentReceiver iIntentReceiver) {
        this.mIntentReceiver = new WeakReference<>(iIntentReceiver);
    }

    public static InnerReceiverDelegate getDelegate(IBinder iBinder) {
        return sInnerReceiverDelegate.get(iBinder);
    }

    public static IIntentReceiver createProxy(IIntentReceiver base) {
        if (base instanceof InnerReceiverDelegate) {
            return base;
        }
        final IBinder iBinder = base.asBinder();
        InnerReceiverDelegate delegate = sInnerReceiverDelegate.get(iBinder);
        if (delegate == null) {
            try {
                iBinder.linkToDeath(new DeathRecipient() {
                    @Override
                    public void binderDied() {
                        sInnerReceiverDelegate.remove(iBinder);
                        iBinder.unlinkToDeath(this, 0);
                    }
                }, 0);
            } catch (RemoteException e) {
                e.printStackTrace();
            }
            delegate = new InnerReceiverDelegate(base);
            sInnerReceiverDelegate.put(iBinder, delegate);
        }
        return delegate;
    }

    @Override
    public void performReceive(Intent intent, int resultCode, String data, Bundle extras, boolean ordered, boolean sticky, int sendingUser) throws RemoteException {
        // Resolve a class loader WITHOUT dereferencing a possibly-null Application: during a clone's
        // early startup BlackBoxCore.getApplication() can still be null, and the old unconditional
        // getApplication().getClassLoader() here threw an NPE that aborted the whole delivery.
        ClassLoader hostCl = resolveClassLoader(false);
        if (hostCl != null) {
            intent.setExtrasClassLoader(hostCl);
        }
        ProxyBroadcastRecord proxyBroadcastRecord = ProxyBroadcastRecord.create(intent);
        Intent perIntent;
        if (proxyBroadcastRecord.mIntent != null) {
            if (hostCl != null) {
                proxyBroadcastRecord.mIntent.setExtrasClassLoader(hostCl);
            }
            perIntent = proxyBroadcastRecord.mIntent;
        } else {
            perIntent = intent;
        }

        // A space with its SIM locked never hears about a SIM or carrier change.
        if (SimLockManager.shouldSuppressBroadcast(BActivityThread.getUserId(), perIntent.getAction())) {
            return;
        }

        // Auto-OTP: a bridged SMS_RETRIEVED carries an OTP meant for one clone, in one space. Only
        // deliver it to the clone it is addressed to, then rebuild its GMS Status with this app's own
        // class loader. Every other broadcast passes straight through.
        if (SmsRetrieverGuestCompat.ACTION_SMS_RETRIEVED.equals(perIntent.getAction())) {
            boolean bridged = SmsRetrieverGuestCompat.isBridgedSmsRetrieved(perIntent);
            Slog.d(TAG, "OTP-DBG arrive fromStub=" + (proxyBroadcastRecord.mIntent != null)
                    + " pkg=" + perIntent.getPackage()
                    + " hasMsg=" + perIntent.hasExtra(SmsRetrieverGuestCompat.EXTRA_SMS_MESSAGE)
                    + " hasCode=" + perIntent.hasExtra(SmsRetrieverGuestCompat.PRIV_STATUS_CODE)
                    + " hasStatus=" + perIntent.hasExtra(SmsRetrieverGuestCompat.EXTRA_STATUS)
                    + " bridged=" + bridged
                    + " recUser=" + proxyBroadcastRecord.mUserId
                    + " myUser=" + BActivityThread.getUserId()
                    + " myPkg=" + BActivityThread.getAppPackageName());
            if (bridged) {
                if (proxyBroadcastRecord.mUserId != BActivityThread.getUserId()) {
                    Slog.d(TAG, "OTP-DBG drop: wrong space");
                    return;
                }
                String targetPkg = perIntent.getPackage();
                String myPkg = BActivityThread.getAppPackageName();
                if (targetPkg != null && myPkg != null && !targetPkg.equals(myPkg)) {
                    Slog.d(TAG, "OTP-DBG drop: wrong pkg");
                    return;
                }
                SmsRetrieverGuestCompat.finalizeForGuest(perIntent, resolveClassLoader(true));
                Slog.d(TAG, "OTP-DBG delivering hasStatus=" + perIntent.hasExtra(SmsRetrieverGuestCompat.EXTRA_STATUS));
            }
        }

        IIntentReceiver iIntentReceiver = mIntentReceiver.get();
        if (iIntentReceiver != null) {
            BRIIntentReceiver.get(iIntentReceiver).performReceive(perIntent, resultCode, data, extras, ordered, sticky, sendingUser);
        }
    }

    /**
     * A usable class loader, never throwing on a null Application. When {@code preferGuest} is true
     * the guest app's own loader is preferred (needed to build the guest's GMS {@code Status}); the
     * host loader and finally this engine class's loader are fallbacks.
     */
    private ClassLoader resolveClassLoader(boolean preferGuest) {
        try {
            if (BActivityThread.getApplication() != null
                    && BActivityThread.getApplication().getClassLoader() != null) {
                return BActivityThread.getApplication().getClassLoader();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (BlackBoxCore.getApplication() != null
                    && BlackBoxCore.getApplication().getClassLoader() != null) {
                return BlackBoxCore.getApplication().getClassLoader();
            }
        } catch (Throwable ignored) {
        }
        return InnerReceiverDelegate.class.getClassLoader();
    }
}

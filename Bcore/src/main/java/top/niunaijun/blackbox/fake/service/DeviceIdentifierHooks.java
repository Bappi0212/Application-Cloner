package top.niunaijun.blackbox.fake.service;

import android.os.Build;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import top.niunaijun.blackbox.fake.device.DeviceSpoofManager;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethods;

/**
 * The calls that hand out telephony identifiers, shared by every binder proxy that carries them
 * (telephony, iphonesubinfo and the interface TelephonyManager caches).
 *
 * Every call is first made for real. Where the system reveals an identifier, an app in a space
 * with device spoofing on gets the identifier of its space instead. Where the system refuses, as
 * every Android since 10 does for ordinary apps, the app gets that same refusal: nothing, a
 * placeholder or a SecurityException. An app never finds more here than on a real phone, and an
 * app with spoofing off gets the system's own answer.
 */
public class DeviceIdentifierHooks {

    static Object real(Object who, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(who, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }

    /** Whether the system handed out an actual identifier, and not nothing or a placeholder. */
    static boolean isRevealed(Object value) {
        return value instanceof String && !((String) value).isEmpty()
                && !Build.UNKNOWN.equals(value);
    }

    @ProxyMethods({"getDeviceId", "getDeviceIdForPhone", "getDeviceIdWithFeature",
            "getImeiForSlot", "getImeiForSubscriber", "getPrimaryImei"})
    public static class Imei extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Object real = real(who, method, args);
            String imei = DeviceSpoofManager.getImeiForCurrentApp();
            return imei != null && isRevealed(real) ? imei : real;
        }
    }

    @ProxyMethods({"getTypeAllocationCodeForSlot"})
    public static class TypeAllocationCode extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Object real = real(who, method, args);
            String imei = DeviceSpoofManager.getImeiForCurrentApp();
            return imei != null && isRevealed(real) ? imei.substring(0, 8) : real;
        }
    }

    @ProxyMethods({"getMeidForSlot", "getMeidForSubscriber"})
    public static class Meid extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Object real = real(who, method, args);
            String meid = DeviceSpoofManager.getMeidForCurrentApp();
            return meid != null && isRevealed(real) ? meid : real;
        }
    }

    @ProxyMethods({"getManufacturerCodeForSlot"})
    public static class ManufacturerCode extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Object real = real(who, method, args);
            String meid = DeviceSpoofManager.getMeidForCurrentApp();
            return meid != null && isRevealed(real) ? meid.substring(0, 8) : real;
        }
    }

    @ProxyMethods({"getSubscriberId", "getSubscriberIdForSubscriber", "getSubscriberIdWithFeature"})
    public static class SubscriberId extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Object real = real(who, method, args);
            if (!DeviceSpoofManager.isActiveForCurrentApp() || !isRevealed(real)) {
                return real;
            }
            return DeviceSpoofManager.getSubscriberIdForCurrentApp();
        }
    }

    @ProxyMethods({"getIccSerialNumber", "getIccSerialNumberForSubscriber",
            "getIccSerialNumberWithFeature"})
    public static class IccSerialNumber extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Object real = real(who, method, args);
            if (!DeviceSpoofManager.isActiveForCurrentApp() || !isRevealed(real)) {
                return real;
            }
            return DeviceSpoofManager.getIccSerialForCurrentApp();
        }
    }
}

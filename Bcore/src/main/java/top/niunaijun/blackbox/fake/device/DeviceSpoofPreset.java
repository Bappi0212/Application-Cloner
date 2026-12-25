package top.niunaijun.blackbox.fake.device;

import android.os.Build;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A device a space can present itself as.
 *
 * Every entry carries the build fingerprints that were really published for that device, one per
 * Android release, so the fingerprint a space reports can follow the Android version the phone is
 * actually running (the OS version itself is never spoofed).
 */
public final class DeviceSpoofPreset {
    public final String label;
    public final String manufacturer;
    public final String brand;
    public final String model;
    public final String device;
    public final String product;
    /** Pairs of {androidRelease, "buildId/incremental"}, ordered by release. */
    private final String[][] builds;
    /** True for the entries that new spaces are assigned at random. */
    public final boolean autoAssignable;

    private DeviceSpoofPreset(String label, String manufacturer, String brand, String model,
                              String device, String product, boolean autoAssignable,
                              String[][] builds) {
        this.label = label;
        this.manufacturer = manufacturer;
        this.brand = brand;
        this.model = model;
        this.device = device;
        this.product = product;
        this.autoAssignable = autoAssignable;
        this.builds = builds;
    }

    private static final String[][] PIXEL_6 = {
            {"13", "TQ3A.230901.001/10750268"},
            {"14", "AP2A.240905.003.F1/12235381"},
            {"15", "BP1A.250505.005/13277524"},
            {"16", "BP2A.250605.031.A5/13701493"},
    };
    private static final String[][] PIXEL_6A = {
            {"13", "TQ3A.230901.001/10750268"},
            {"14", "AP2A.240905.003.F1/12235381"},
            {"15", "BP1A.250505.005/13277524"},
            {"16", "BP2A.250705.008.A1/13673213"},
    };
    private static final String[][] PIXEL_7 = {
            {"13", "TQ3A.230901.001/10750268"},
            {"14", "AP2A.240905.003/12231197"},
            {"15", "BP1A.250505.005.B1/13277630"},
            {"16", "BP2A.250805.005/13691446"},
    };
    private static final String[][] PIXEL_8 = {
            {"14", "AP2A.240905.003/12231197"},
            {"15", "BP1A.250505.005.B1/13277630"},
            {"16", "BP2A.250805.005/13691446"},
    };
    private static final String[][] PIXEL_8A = {
            {"14", "AP2A.240905.003.A1/12234140"},
            {"15", "BP1A.250505.005.B1/13277630"},
            {"16", "BP2A.250805.005/13691446"},
    };
    private static final String[][] PIXEL_9 = {
            {"15", "BP1A.250505.005/13277524"},
            {"16", "BP2A.250805.005/13691446"},
    };
    private static final String[][] PIXEL_9A = {
            {"16", "BP2A.250805.005/13691446"},
    };

    private static final List<DeviceSpoofPreset> PRESETS;

    static {
        List<DeviceSpoofPreset> list = new ArrayList<>();
        list.add(pixel("Pixel 6", "oriole", PIXEL_6));
        list.add(pixel("Pixel 6 Pro", "raven", PIXEL_6));
        list.add(pixel("Pixel 6a", "bluejay", PIXEL_6A));
        list.add(pixel("Pixel 7", "panther", PIXEL_7));
        list.add(pixel("Pixel 7 Pro", "cheetah", PIXEL_7));
        list.add(pixel("Pixel 7a", "lynx", PIXEL_7));
        list.add(pixel("Pixel 8", "shiba", PIXEL_8));
        list.add(pixel("Pixel 8 Pro", "husky", PIXEL_8));
        list.add(pixel("Pixel 8a", "akita", PIXEL_8A));
        list.add(pixel("Pixel 9", "tokay", PIXEL_9));
        list.add(pixel("Pixel 9 Pro", "caiman", PIXEL_9));
        list.add(pixel("Pixel 9a", "tegu", PIXEL_9A));
        list.add(new DeviceSpoofPreset("OnePlus 12", "OnePlus", "OnePlus", "CPH2573",
                "OP595DL1", "CPH2573IN", false, new String[][]{
                {"16", "BP2A.250605.015/U.R4T3.248d671-27dbe8-27dbe5"},
        }));
        list.add(new DeviceSpoofPreset("Xiaomi 13 Pro", "Xiaomi", "Xiaomi", "2210132C",
                "nuwa", "nuwa", false, new String[][]{
                {"15", "AQ3A.240912.001/OS2.0.215.0.VMBCNXM"},
        }));
        list.add(new DeviceSpoofPreset("Motorola Edge 40 Pro", "motorola", "motorola",
                "motorola edge 40 pro", "rtwo", "rtwo_g", false, new String[][]{
                {"15", "V1TRS35H.60-33-7/2590e-1eb53d"},
        }));
        list.add(new DeviceSpoofPreset("Sony Xperia 5 V", "Sony", "Sony", "XQ-DQ72",
                "XQ-DQ72", "XQ-DQ72", false, new String[][]{
                {"15", "67.2.A.3.115/067002A003011500521143226"},
        }));
        list.add(new DeviceSpoofPreset("Fairphone 5", "Fairphone", "Fairphone", "FP5",
                "FP5", "FP5", false, new String[][]{
                {"15", "AQ3A.240912.001/VT2I"},
        }));
        PRESETS = Collections.unmodifiableList(list);
    }

    private static DeviceSpoofPreset pixel(String model, String codename, String[][] builds) {
        return new DeviceSpoofPreset("Google " + model, "Google", "google", model,
                codename, codename, true, builds);
    }

    public static List<DeviceSpoofPreset> all() {
        return PRESETS;
    }

    /** The Android release this phone really runs, as the leading number of the version string. */
    public static int hostRelease() {
        switch (Build.VERSION.SDK_INT) {
            case 31:
            case 32:
                return 12;
            case 33:
                return 13;
            case 34:
                return 14;
            case 35:
                return 15;
            case 36:
                return 16;
            default:
                return Build.VERSION.SDK_INT < 31 ? 11 : 17;
        }
    }

    public boolean supportsRelease(int release) {
        String wanted = String.valueOf(release);
        for (String[] build : builds) {
            if (build[0].equals(wanted)) {
                return true;
            }
        }
        return false;
    }

    /** The published fingerprint whose Android release is closest to {@code release}. */
    public String fingerprintFor(int release) {
        String[] best = builds[0];
        int bestDistance = Integer.MAX_VALUE;
        for (String[] build : builds) {
            int distance = Math.abs(Integer.parseInt(build[0]) - release);
            // On a tie the newer build wins: it is listed later.
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = build;
            }
        }
        return brand + "/" + product + "/" + device + ":" + best[0] + "/" + best[1]
                + ":user/release-keys";
    }

    public String fingerprintForHost() {
        return fingerprintFor(hostRelease());
    }

    /** The profile for this device, keeping the identifiers that belong to the space. */
    public DeviceSpoofProfile toProfile(String serial, String androidId) {
        return new DeviceSpoofProfile(manufacturer, brand, model, device, product,
                fingerprintForHost(), serial, androidId);
    }
}

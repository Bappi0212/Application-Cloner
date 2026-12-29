package top.niunaijun.blackbox.fake.device;

import android.text.TextUtils;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * One captured SIM, as a space remembers it. Plain data: the scalar facts an app reads back when it
 * checks "is my SIM still here?" — slot, subscription id, operator (MCCMNC), carrier and display
 * names, country, and, where the host could read them, the ICCID and phone number. The full
 * {@link android.telephony.SubscriptionInfo} objects are kept separately (parcelled) by
 * {@link SimLockManager}; this holder is what the UI shows and what the telephony hooks answer with.
 */
public final class SimEntry {
    public final int slotIndex;
    public final int subscriptionId;
    public final String simOperator;      // MCCMNC, e.g. "47001"
    public final String simOperatorName;  // e.g. "Grameenphone"
    public final String displayName;      // e.g. "Grameenphone"
    public final String carrierName;      // e.g. "Grameenphone"
    public final String countryIso;       // e.g. "bd"
    public final String iccid;            // may be empty on Android 10+ for a non-privileged host
    public final String number;           // may be empty when the host cannot read it

    public SimEntry(int slotIndex, int subscriptionId, String simOperator, String simOperatorName,
                    String displayName, String carrierName, String countryIso, String iccid,
                    String number) {
        this.slotIndex = slotIndex;
        this.subscriptionId = subscriptionId;
        this.simOperator = emptyIfNull(simOperator);
        this.simOperatorName = emptyIfNull(simOperatorName);
        this.displayName = emptyIfNull(displayName);
        this.carrierName = emptyIfNull(carrierName);
        this.countryIso = emptyIfNull(countryIso);
        this.iccid = emptyIfNull(iccid);
        this.number = emptyIfNull(number);
    }

    /** The MCC (first three digits of the operator), or empty when unknown. */
    public String mcc() {
        return simOperator.length() >= 3 ? simOperator.substring(0, 3) : "";
    }

    /** The MNC (the operator digits after the MCC), or empty when unknown. */
    public String mnc() {
        return simOperator.length() > 3 ? simOperator.substring(3) : "";
    }

    JSONObject toJson() throws JSONException {
        JSONObject json = new JSONObject();
        json.put("slot", slotIndex);
        json.put("subId", subscriptionId);
        json.put("simOperator", simOperator);
        json.put("simOperatorName", simOperatorName);
        json.put("displayName", displayName);
        json.put("carrierName", carrierName);
        json.put("countryIso", countryIso);
        json.put("iccid", iccid);
        json.put("number", number);
        return json;
    }

    static SimEntry fromJson(JSONObject json) {
        return new SimEntry(
                json.optInt("slot", -1),
                json.optInt("subId", -1),
                json.optString("simOperator", ""),
                json.optString("simOperatorName", ""),
                json.optString("displayName", ""),
                json.optString("carrierName", ""),
                json.optString("countryIso", ""),
                json.optString("iccid", ""),
                json.optString("number", ""));
    }

    private static String emptyIfNull(String value) {
        return value == null ? "" : value;
    }

    /** A short human label for the UI, e.g. "SIM 1 · Grameenphone". */
    public String label() {
        String name = !TextUtils.isEmpty(displayName) ? displayName
                : !TextUtils.isEmpty(carrierName) ? carrierName
                : !TextUtils.isEmpty(simOperatorName) ? simOperatorName
                : simOperator;
        return "SIM " + (slotIndex + 1) + (TextUtils.isEmpty(name) ? "" : " \u00B7 " + name);
    }
}

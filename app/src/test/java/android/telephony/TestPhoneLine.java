package android.telephony;

// The SDK stub constructor is package-private. Unexpected reads on the default line must fail the test.
public abstract class TestPhoneLine extends TelephonyManager {
    @Override public String getNetworkCountryIso(){throw new AssertionError("unexpected network region read");}
    @Override public String getSimCountryIso(){throw new AssertionError("unexpected SIM region read");}
}

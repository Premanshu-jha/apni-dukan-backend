package in.apnidukan.auth.notify;

import java.util.Locale;

/**
 * Which Clozest app asked for a code. Each Android app has its own SMS Retriever app hash (from its Play app-signing
 * certificate), and the SMS must end with that app's hash for the phone to hand the code to the app.
 */
public enum OtpApp {
    CUSTOMER, PARTNER;

    /** The app named in a request, or null when it is missing or unknown (then the plain OTP template is used). */
    public static OtpApp of(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}

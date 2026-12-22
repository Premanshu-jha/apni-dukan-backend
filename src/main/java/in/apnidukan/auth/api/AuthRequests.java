package in.apnidukan.auth.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Request bodies for the sign-in endpoints. Phone and email formats are checked in the service. */
public final class AuthRequests {

    private AuthRequests() {
    }

    /** @param captchaToken the Cloudflare Turnstile widget's token; required once TURNSTILE_SECRET_KEY is set */
    /**
     * @param app optional: CUSTOMER or PARTNER, the app that asks, so the SMS carries that app's hash and the app can
     *            read the code by itself. Missing or anything else: the plain code SMS.
     */
    public record SendOtp(@NotBlank @Size(max = 20) String phone, @Size(max = 2048) String captchaToken,
                          @Size(max = 20) String app) {
    }

    /** @param device optional label shown later in "signed-in devices", e.g. "Redmi Note 12" */
    public record VerifyOtp(@NotBlank @Size(max = 20) String phone, @NotBlank @Size(max = 10) String code,
                            @Size(max = 200) String device) {
    }

    /**
     * Agreeing to the privacy policy of the app asking.
     *
     * @param version the policy's version the app showed (its date, as policyVersion in the person's answer)
     * @param adult   true: the person confirmed they are 18 or older
     */
    public record Consent(@Size(max = 20) String version, Boolean adult) {
    }

    public record Refresh(@NotBlank @Size(max = 100) String refreshToken, @Size(max = 200) String device) {
    }

    public record Logout(@NotBlank @Size(max = 100) String refreshToken) {
    }

    /** The code from the admin sign-in email (the admin website's second step). */
    public record AdminCode(@NotBlank @Size(max = 10) String code) {
    }

    /** @param phoneCode only when replacing an already verified email: the code from /email/change-phone-code */
    public record SendEmailCode(@NotBlank @Size(max = 254) String email, @Size(max = 10) String phoneCode) {
    }

    public record VerifyEmail(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 10) String code) {
    }

    /**
     * @param idToken   the ID token Google gave the app, asked for with the nonce of /email/google/start
     * @param phoneCode only when replacing an already verified email: the code from /email/change-phone-code
     */
    public record GoogleEmailToken(@NotBlank @Size(max = 4096) String idToken, @Size(max = 10) String phoneCode) {
    }

    /** @param code the 6-digit code from POST /auth/me/edit-code */
    public record EditUnlock(@NotBlank @Size(max = 10) String code) {
    }

    /** @param code the 6-digit code from POST /auth/me/delete-code */
    public record DeleteAccount(@NotBlank @Size(max = 10) String code) {
    }

    /** @param captchaToken as in SendOtp */
    public record StartRecovery(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 20) String newPhone,
                                @Size(max = 2048) String captchaToken) {
    }

    public record CompleteRecovery(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 10) String emailCode,
                                   @NotBlank @Size(max = 20) String newPhone,
                                   @NotBlank @Size(max = 10) String phoneCode, @Size(max = 200) String device) {
    }

    /** Changing your phone number, step 1: the new number (10 digits; +91 or a leading 0 are fine). */
    public record SendPhoneChangeCode(@NotBlank @Size(max = 20) String newPhone) {
    }

    /**
     * Step 2: the code sent to the new number, and the second code (sent to your verified email, or without one to the
     * number you have now; step 1 says which).
     */
    public record ChangePhone(@NotBlank @Size(max = 20) String newPhone, @NotBlank @Size(max = 10) String phoneCode,
                              @NotBlank @Size(max = 10) String secondCode, @Size(max = 200) String device) {
    }

    /** Your name as salons and shops see it, e.g. "Ravi". 2 to 60 characters after cleaning. */
    /**
     * PATCH /me: each field only when sent. {@code name} 2 to 60 characters; {@code language} one of en, hi, te, mr,
     * ta, kn, or null to clear it (a property left out changes nothing, which a record can't tell from null).
     */
    public static final class UpdateMe {
        @Size(min = 2, max = 60)
        private String name;
        private String language;
        private boolean languageSent;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getLanguage() {
            return language;
        }

        public void setLanguage(String language) {
            this.language = language;
            this.languageSent = true;
        }

        /** True when the body had "language" (null included). */
        public boolean languageSent() {
            return languageSent;
        }
    }
}

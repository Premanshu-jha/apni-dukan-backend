package in.apnidukan.auth.api;

import in.apnidukan.auth.domain.AdminRole;
import in.apnidukan.auth.domain.User;
import in.apnidukan.auth.service.AuthService;
import in.apnidukan.auth.service.AuthTokens;

import java.time.Instant;
import java.util.UUID;

public final class AuthResponses {

    private AuthResponses() {
    }

    /**
     * @param admin           true for the admin website's users (ADMIN or SUPER_ADMIN)
     * @param adminRole       NONE, ADMIN or SUPER_ADMIN
     * @param language        the language the person chose ("hi", "te", ...), or null (none chosen: English)
     * @param adminCodeNeeded an admin whose sign-in on this device still has to pass the admin website's email step
     *                        (POST /auth/admin-code/send, then /verify); false for everyone else
     * @param consentNeeded   the person hasn't agreed to the privacy policy in force for the app asking (customer or
     *                        partner; see PolicyConsents): the app asks first (POST /auth/me/consent). False on the
     *                        admin website.
     * @param policyVersion   that policy's version (the date it last changed), sent back when agreeing; null on the
     *                        admin website
     * @param customersSeePhone he owns a salon whose page shows customers this phone, whatever it is changed to: said before he
     *                        changes it (SignInNumberSeen). Null: not looked up in this answer (sign-in, refresh, the admin
     *                        website's step); GET /auth/me has it. After "lost phone" with
     *                        the number it has already: false, as nothing changed
     */
    public record UserResponse(UUID id, String phone, String name, String email, boolean emailVerified,
                               boolean admin, AdminRole adminRole, String language, boolean adminCodeNeeded,
                               boolean consentNeeded, String policyVersion, Boolean customersSeePhone) {
        static UserResponse from(User u, boolean adminCodeNeeded, Consent consent, Boolean customersSeePhone) {
            return new UserResponse(u.getId(), u.getPhone(), u.getName(), u.getEmail(), u.isEmailVerified(),
                    u.isAdmin(), u.getAdminRole(), u.getLanguage(), adminCodeNeeded, consent.needed(),
                    consent.version(), customersSeePhone);
        }
    }

    /** Whether the app asking must still get the person's consent to its privacy policy, and its version. */
    record Consent(boolean needed, String version) {
        static final Consent NONE = new Consent(false, null);
    }

    /**
     * @param newUser true the first time this phone signs in: the app then asks for email and shop registration
     */
    public record TokenResponse(String accessToken, Instant accessExpiresAt,
                                String refreshToken, Instant refreshExpiresAt,
                                UserResponse user, boolean newUser) {
        static TokenResponse from(AuthTokens t, Consent consent) {
            return new TokenResponse(t.accessToken(), t.accessExpiresAt(), t.refreshToken(), t.refreshExpiresAt(),
                    UserResponse.from(t.user(), t.adminCodeNeeded(), consent, t.customersSeePhone()), t.newUser());
        }
    }

    /** After the admin email step: a new access token with admin access (the refresh token stays the same). */
    public record AdminAccessResponse(String accessToken, Instant accessExpiresAt, UserResponse user) {
        static AdminAccessResponse from(AuthService.AdminAccess a) {
            return new AdminAccessResponse(a.accessToken(), a.accessExpiresAt(),
                    UserResponse.from(a.user(), false, Consent.NONE, null));
        }
    }
}

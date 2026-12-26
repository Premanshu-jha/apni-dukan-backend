package in.apnidukan.auth.service;

import in.apnidukan.auth.domain.User;
import in.apnidukan.auth.repo.PolicyConsentStore;
import in.apnidukan.auth.repo.UserRepository;
import in.apnidukan.common.context.AdsConsent;
import in.apnidukan.common.context.PublicNumberConsent;
import in.apnidukan.common.context.SalonPageConsent;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.privacy.SecurityLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Consent to the privacy policy (DPDP Act, section 6): each side of Clozest has its own policy (the customer app's,
 * the partner app's), with a version (the date it last changed: {@code app.policy.customer-version},
 * {@code app.policy.partner-version}). A person agrees to the version of the side they use, once, confirming they are
 * 18 or older; when that version changes, the app asks again ({@code consentNeeded} in the person's answer). Which
 * side a request comes from is what the app says (X-Clozest-Client), else the website it came from (Origin); the admin
 * website, and a call from no Clozest app, need no consent here (the team works under its own terms).
 */
@Service
public class PolicyConsents implements AdsConsent, SalonPageConsent, PublicNumberConsent {

    public static final String CUSTOMER = "CUSTOMER";
    public static final String PARTNER = "PARTNER";

    private static final Logger log = LoggerFactory.getLogger(PolicyConsents.class);

    private final PolicyConsentStore store;
    private final UserRepository users;
    private final SecurityLog securityLog;
    private final Clock clock;
    private final String customerVersion;
    private final String partnerVersion;
    /** The first version of the customer app's policy that names ads; null: none yet. */
    private final String adsVersion;
    /**
     * The first version of the partner app's policy that names what a salon's web page shows of it, such as its address (its
     * free times are there without it); null: none yet.
     */
    private final String salonPageVersion;
    /** The first version of the partner app's policy that says every customer sees the salon's number; null: none yet. */
    private final String publicNumberVersion;

    public PolicyConsents(PolicyConsentStore store, UserRepository users, SecurityLog securityLog, Clock clock,
                          @Value("${app.policy.customer-version}") String customerVersion,
                          @Value("${app.policy.partner-version}") String partnerVersion,
                          @Value("${app.policy.ads-version}") String adsVersion,
                          @Value("${app.policy.salon-page-version}") String salonPageVersion,
                          @Value("${app.policy.public-number-version}") String publicNumberVersion) {
        this.store = store;
        this.users = users;
        this.securityLog = securityLog;
        this.clock = clock;
        this.customerVersion = checked("app.policy.customer-version", customerVersion);
        this.partnerVersion = checked("app.policy.partner-version", partnerVersion);
        this.adsVersion = adsVersion.isBlank() ? null : checked("app.policy.ads-version", adsVersion);
        this.salonPageVersion = salonPageVersion.isBlank() ? null
                : checked("app.policy.salon-page-version", salonPageVersion);
        this.publicNumberVersion = publicNumberVersion.isBlank() ? null
                : checked("app.policy.public-number-version", publicNumberVersion);
        if (this.adsVersion == null) {
            log.info("app.policy.ads-version isn't set: nobody is shown salons' ads");
        } else if (this.adsVersion.compareTo(this.customerVersion) > 0) {
            log.warn("app.policy.ads-version is later than app.policy.customer-version: nobody can agree to it yet, so nobody "
                    + "is shown salons' ads");
        }
    }

    /** Agreed to that version or a later one, in the customer app: agreeing in the partner app says nothing of ads. */
    @Override
    @Transactional(readOnly = true)
    public boolean given(UUID userId) {
        return adsVersion != null && store.hasSince(userId, CUSTOMER, adsVersion);
    }

    private static String checked(String name, String version) {
        if (version == null || !version.strip().matches("\\d{4}-\\d{2}-\\d{2}")) {
            throw new IllegalStateException(name + " must be the date the policy last changed, like 2026-12-03");
        }
        return version.strip();
    }

    /**
     * The side a request comes from: CUSTOMER or PARTNER, or empty for the admin website or a call from no Clozest
     * page (the same reading as the analytics' ActivityMarks.side).
     */
    public static Optional<String> sideOf(String client, String origin) {
        if (client != null) {
            switch (client.strip().toLowerCase(Locale.ROOT)) {
                case "partner-app", "partner-web" -> {
                    return Optional.of(PARTNER);
                }
                case "customer-app", "customer-web" -> {
                    return Optional.of(CUSTOMER);
                }
                case "admin-web" -> {
                    return Optional.empty();
                }
                default -> {
                    // not one of ours: judged by the page it came from
                }
            }
        }
        if (origin == null || origin.isBlank()) {
            return Optional.empty();
        }
        String host = origin.strip().toLowerCase(Locale.ROOT).replaceFirst("^https?://", "");
        if (host.startsWith("admin.")) {
            return Optional.empty();
        }
        // partner-app.: the partner Play Store app's own address (its capacitor.config.ts hostname)
        return Optional.of(host.startsWith("partner.") || host.startsWith("partner-app.") ? PARTNER : CUSTOMER);
    }

    /** {@link SalonPageConsent}: agreed to in the partner app, by the owner it has now. */
    @Override
    @Transactional(readOnly = true)
    public boolean wholeSalonPage(UUID shopId) {
        return salonPageVersion != null && store.ownerHasSince(shopId, PARTNER, salonPageVersion);
    }

    /** {@link PublicNumberConsent}: agreed to in the partner app, by the owner it has now. */
    @Override
    @Transactional(readOnly = true)
    public boolean numberShown(UUID shopId) {
        return publicNumberVersion != null && store.ownerHasSince(shopId, PARTNER, publicNumberVersion);
    }

    /** The version of a side's policy in force now; null for no side. */
    public String version(Optional<String> side) {
        return side.map(s -> PARTNER.equals(s) ? partnerVersion : customerVersion).orElse(null);
    }

    /** Whether this person still has to agree to the side's policy in force (false for no side). */
    @Transactional(readOnly = true)
    public boolean needed(UUID userId, Optional<String> side) {
        return side.isPresent() && !store.has(userId, side.get(), version(side));
    }

    /**
     * Records that the person agreed to {@code version} of the side's policy and confirmed they are 18 or older.
     * 400 UNKNOWN_APP (no side: the admin website, a script), 400 VALIDATION_FAILED (details.adult) without the
     * confirmation, 409 POLICY_CHANGED (details.version: the one in force) when the app showed an older version (it
     * reloads the policy and asks again). Agreeing again to the same version changes nothing.
     */
    @Transactional
    public User accept(UUID userId, Optional<String> side, String version, Boolean adult, String ip) {
        if (side.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_APP",
                    "Agree to the privacy policy from the Clozest app.");
        }
        if (!Boolean.TRUE.equals(adult)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Clozest is for people aged 18 or over.",
                    Map.<String, Object>of("adult", "Confirm you are 18 or older"));
        }
        String current = version(side);
        if (version == null || !current.equals(version.strip())) {
            throw new ApiException(HttpStatus.CONFLICT, "POLICY_CHANGED",
                    "Our privacy policy has changed. Read the new one, then agree.", Map.<String, Object>of("version", current));
        }
        // The person's row, held while this commits: an account deleted meanwhile agrees to nothing
        User user = users.lockById(userId).filter(u -> !u.isDeleted())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "NOT_SIGNED_IN", "Sign in first."));
        if (store.insert(userId, side.get(), current, clock.instant(), ip)) {
            securityLog.record(SecurityLog.Kind.CONSENT_GIVEN, userId, Map.of("side", side.get(), "version", current,
                    "adult", true));
        }
        return user;
    }
}

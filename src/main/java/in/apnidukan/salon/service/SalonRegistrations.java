package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.SalonRegistrationViews.OwnerRegistration;
import in.apnidukan.salon.api.SalonRegistrationViews.RegistrationShown;
import in.apnidukan.salon.api.SalonRegistrationViews.SetRegistration;
import in.apnidukan.salon.domain.RegistrationKind;
import in.apnidukan.salon.domain.SalonRegistration;
import in.apnidukan.salon.repo.SalonRegistrationStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * "Do you have any of these?": the owner of a live salon says which paper his business has, and the salon's page tells
 * customers exactly that. No answer, or any answer, changes nothing else: not the salon's bookings, nor its place in the
 * list. The number is only checked for its form, and is never put in a log, a notification or an error.
 */
@Service
public class SalonRegistrations {

    /** "Not sure" is asked again after this long. */
    static final Duration ASK_AGAIN = Duration.ofDays(30);

    private final SalonAccess access;
    private final ShopMemberships memberships;
    private final ShopDirectory shops;
    private final SalonRegistrationStore store;
    private final Clock clock;

    public SalonRegistrations(SalonAccess access, ShopMemberships memberships, ShopDirectory shops,
                              SalonRegistrationStore store, Clock clock) {
        this.access = access;
        this.memberships = memberships;
        this.shops = shops;
        this.store = store;
        this.clock = clock;
    }

    /** Owner only (403 OWNER_ONLY); 409 SALON_NOT_LIVE before the salon is approved, or while it is suspended. */
    @Transactional(readOnly = true)
    public OwnerRegistration get(UUID userId) {
        UUID shopId = access.owner(userId).shopId();
        if (shops.find(shopId).filter(s -> "APPROVED".equals(s.status())).isEmpty()) {
            throw notLive();
        }
        return OwnerRegistration.of(store.find(shopId).orElse(null), clock.instant());
    }

    /**
     * Saves the answer in place of the one before; as get(), and 400 when the number is missing or can't be one. The shop's
     * and the owner's rows are held: two saves at once are one after the other (the last one stays, whole), and a closing
     * or a hand-over either sees this answer and takes it out, or went first and this is refused.
     */
    @Transactional
    public OwnerRegistration save(UUID userId, SetRegistration in) {
        UUID shopId = access.owner(userId).shopId();
        String number = in.kind().numbered() ? number(in) : null;
        if (!memberships.lockOwner(shopId, userId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can do this.");
        }
        if (!shops.approvedNow(shopId)) {
            throw notLive();
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);   // what the database stores
        SalonRegistration answer = new SalonRegistration(in.kind(), number, now,
                in.kind() == RegistrationKind.NOT_SURE ? now.plus(ASK_AGAIN) : null);
        store.save(shopId, answer, userId);
        return OwnerRegistration.of(answer, now);
    }

    /** What customers are told of this salon: always something. */
    RegistrationShown shown(UUID shopId) {
        return RegistrationShown.of(store.find(shopId).orElse(null));
    }

    /** Whether the Dashboard asks the owner now. */
    boolean waiting(UUID shopId, Instant now) {
        return store.waiting(shopId, now);
    }

    private static String number(SetRegistration in) {
        if (in.number() == null || in.number().isBlank()) {
            throw SalonCalendar.invalid("number", "is needed");
        }
        return SalonRegistration.number(in.kind(), in.number()).orElseThrow(() -> SalonCalendar.invalid("number",
                switch (in.kind()) {
                    case GST -> "is not a valid GST number (15 letters and digits); check for a typo";
                    case UDYAM -> "is not a valid Udyam number (like UDYAM-TS-00-0000000); check for a typo";
                    default -> "is not a valid company number (CIN, 21 letters and digits) or LLP number (like "
                            + "AAA-0000); check for a typo";
                }));
    }

    private static ApiException notLive() {
        return new ApiException(HttpStatus.CONFLICT, "SALON_NOT_LIVE",
                "You can answer this once your salon is live.");
    }
}

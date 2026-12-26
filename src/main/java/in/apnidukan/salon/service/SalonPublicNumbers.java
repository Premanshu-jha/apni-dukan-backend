package in.apnidukan.salon.service;

import in.apnidukan.common.context.NumberCodes;
import in.apnidukan.common.context.PublicNumberConsent;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.PublicNumberViews.Bookings;
import in.apnidukan.salon.api.PublicNumberViews.PublicNumber;
import in.apnidukan.salon.api.PublicNumberViews.WaitingNumber;
import in.apnidukan.salon.repo.PublicNumberStore;
import in.apnidukan.salon.repo.PublicNumberStore.Answer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * "Which number can customers call?" Which one they then see is {@link PublicNumberRule}'s.
 *
 * <p>The owner chooses (403 OWNER_ONLY): the number he signs in with, or another one, confirmed once by a code sent there. A landline
 * can't get an SMS, so our team calls it. What customers see stays until the new one is confirmed. A code is sent and checked with no
 * transaction open.
 */
@Service
public class SalonPublicNumbers {

    private final PublicNumberStore store;
    private final PublicNumberConsent consent;
    private final PublicNumberRule rule;
    private final SalonAccess access;
    private final ShopMemberships memberships;
    private final NumberCodes codes;
    private final RateLimiter limits;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public SalonPublicNumbers(PublicNumberStore store, PublicNumberConsent consent, PublicNumberRule rule, SalonAccess access,
                              ShopMemberships memberships, NumberCodes codes, RateLimiter limits, TransactionTemplate transactions,
                              Clock clock) {
        this.store = store;
        this.consent = consent;
        this.rule = rule;
        this.access = access;
        this.memberships = memberships;
        this.codes = codes;
        this.limits = limits;
        this.transactions = transactions;
        this.clock = clock;
    }

    // ---------- the owner ----------

    public PublicNumber mine(UUID userId) {
        return view(access.owner(userId).shopId(), userId);
    }

    /**
     * The number he signs in with is there at once. Another mobile number gets a code (sent again when he asks again); a landline waits
     * for our team's call. 400 INVALID_PHONE; 429 TOO_MANY_CODES, or TOO_MANY_REQUESTS for a landline changed too often, with Retry-After: what customers see stays as it is.
     */
    public PublicNumber choose(UUID userId, boolean same, String typed, boolean landline, String ip) {
        UUID shopId = access.owner(userId).shopId();
        if (same == (typed != null && !typed.isBlank())) {
            throw SalonCalendar.invalid("number", "send a number, or sameAsSignIn");
        }
        if (same) {
            save(shopId, userId, now -> store.same(shopId, userId, now));
            return view(shopId, userId);
        }
        String number = landline ? landline(typed) : codes.mobile(typed);
        if (number.equals(rule.phoneOf(userId))) {
            save(shopId, userId, now -> store.same(shopId, userId, now));
            return view(shopId, userId);
        }
        Answer had = store.of(shopId).filter(a -> a.ownerId().equals(userId)).orElse(null);
        if (had != null && number.equals(had.number()) && landline == had.landline() && had.next() == null) {
            return view(shopId, userId);   // it is that one already
        }
        if (!landline) {
            codes.send(userId, number, ip);   // first: refused, nothing waits for a code that never came
        } else if (had == null || !number.equals(had.next())) {
            requireLandlinesLeft(userId);
        }
        save(shopId, userId, now -> store.next(shopId, userId, number, landline, now));
        return view(shopId, userId);
    }

    /** Each one is a call of our team to whoever has it. */
    static final int LANDLINES_A_DAY = 3;

    private void requireLandlinesLeft(UUID userId) {
        String key = "landlines:" + userId;
        if (!limits.tryHit(key, LANDLINES_A_DAY, Duration.ofDays(1))) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", "You changed your landline a few times today. Try again "
                    + "tomorrow, or use the number you sign in with for now.").retryAfter(limits.secondsLeft(key));
        }
    }

    /** With the code sent to the waiting number. 409 NOTHING_TO_CONFIRM; the codes' own errors. */
    public PublicNumber confirm(UUID userId, String code, String ip) {
        UUID shopId = access.owner(userId).shopId();
        Answer a = store.of(shopId).filter(x -> x.ownerId().equals(userId) && x.next() != null && !x.nextLandline())
                .orElseThrow(SalonPublicNumbers::nothing);
        codes.verify(userId, a.next(), code, ip);
        save(shopId, userId, now -> {
            if (!store.confirmed(shopId, a.next(), null, now)) {
                throw nothing();   // he chose another one on another phone meanwhile
            }
        });
        return view(shopId, userId);
    }

    private static ApiException nothing() {
        return new ApiException(HttpStatus.CONFLICT, "NOTHING_TO_CONFIRM", "No number waits for a code. Choose it again.");
    }

    /** Holds the owner, so his answer and a hand-over are one after the other. */
    private void save(UUID shopId, UUID userId, Consumer<Instant> write) {
        transactions.executeWithoutResult(s -> {
            if (!memberships.lockOwner(shopId, userId)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can do this.");
            }
            write.accept(now());
        });
    }

    /** 0, the area's code and the number: 040 2345 6789. It may be typed without the 0, or with +91. */
    static String landline(String typed) {
        String digits = typed.replaceAll("[\\s().-]", "").replaceFirst("^\\+?91(?=\\d{10}$)", "").replaceFirst("^0", "");
        if (!digits.matches("[1-9][0-9]{9}")) {
            throw ApiException.badRequest("INVALID_PHONE", "Enter the landline with its area code, like 040 2345 6789.");
        }
        return "0" + digits;
    }

    private PublicNumber view(UUID shopId, UUID userId) {
        Optional<Answer> a = store.of(shopId).filter(x -> x.ownerId().equals(userId));
        boolean settled = a.filter(Answer::settled).isPresent();
        boolean shown = settled && consent.numberShown(shopId);
        boolean stopped = !shown && rule.missing(shopId);
        LocalDate stopsOn = shown || stopped ? null : rule.stopsOn();
        return new PublicNumber(!settled, a.map(Answer::same).orElse(false), settled ? rule.number(a.get()) : null,
                a.map(Answer::landline).orElse(false), a.filter(x -> x.next() != null).map(x -> new WaitingNumber(x.next(),
                x.nextLandline())).orElse(null), a.map(Answer::refused).orElse(false), rule.phoneOf(userId),
                shown, stopped ? Bookings.STOPPED : stopsOn != null ? Bookings.STOP_ON_A_DAY : Bookings.ON, stopsOn,
                a.filter(Answer::takenBack).isPresent());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

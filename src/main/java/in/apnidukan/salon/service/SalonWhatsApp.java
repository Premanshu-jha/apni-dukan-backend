package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.repo.BirthdayStore;
import in.apnidukan.salon.repo.CustomerStore;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.MonthDay;
import java.util.UUID;

/**
 * The salon side of the walk-in WhatsApp and birthdays (Grow and Pro; see WalkInWhatsApp): what the walk-in form
 * shows for a typed number, a customer's WhatsApp and birthday rows on their page, and this month's messages
 * against the plan's cap. Numbers go in request bodies, never in a URL.
 */
@Service
public class SalonWhatsApp {

    private final SalonAccess access;
    private final CustomerStore customers;
    private final BirthdayStore birthdays;
    private final in.apnidukan.common.context.WhatsAppOptOuts optOuts;
    private final WalkInWhatsApp whatsApp;
    private final SalonFeatures features;
    private final in.apnidukan.common.security.RateLimiter limits;
    private final Clock clock;

    /**
     * Numbers one person may look up an hour at the counter, the WhatsApp state and the loyalty number together (a
     * busy day is far fewer; a script finds out little).
     */
    static final int NUMBER_READS_PER_HOUR = 120;
    /** The one count both lookups share, per person (Nikhil's re-check: two counts gave a script 240 an hour). */
    static final String NUMBER_READS = "number-reads:";

    public SalonWhatsApp(SalonAccess access, CustomerStore customers, BirthdayStore birthdays,
                         in.apnidukan.common.context.WhatsAppOptOuts optOuts, WalkInWhatsApp whatsApp,
                         SalonFeatures features, in.apnidukan.common.security.RateLimiter limits, Clock clock) {
        this.limits = limits;
        this.access = access;
        this.customers = customers;
        this.birthdays = birthdays;
        this.optOuts = optOuts;
        this.whatsApp = whatsApp;
        this.features = features;
        this.clock = clock;
    }

    /**
     * A number's state at this salon, for the walk-in form (W01 to W14).
     * @param whatsApp     YES (a yes under the current words: no tick, W12/W14), YES_OLD_WORDS (a yes under the first
     *                     words, reminders only: the normal tick shows, W13), STOPPED (replied STOP: one line, no
     *                     tick, W05), NO (no yes at this salon: the normal tick, W01; a yes at another salon counts
     *                     only there)
     * @param birthday     its birthday at this salon, or null
     * @param available    the salon's plan has WhatsApp (Grow, Pro) and WhatsApp is set up (Deepak 3): false on Start
     *                     or before it is set up, where the tick and its WhatsApp lines aren't shown
     * @param capUsedUp    this month's messages are used up (W04's line); null on Start
     * @param since        when the yes (or the STOP) was given; null for NO
     */
    public record NumberState(String whatsApp, Instant since, Birthday birthday, boolean available,
                              Boolean capUsedUp) {
    }

    /** A number's WhatsApp state at a salon and since when. */
    private record State(String state, Instant since) {
    }

    /** A birthday, day and month. */
    public record Birthday(int month, int day) {

        static Birthday of(MonthDay d) {
            return d == null ? null : new Birthday(d.getMonthValue(), d.getDayOfMonth());
        }
    }

    @Transactional(readOnly = true)
    public NumberState numberState(UUID userId, String typed) {
        Caller c = access.walkIns(userId);
        String phone = SalonDayService.walkInPhone(typed);
        requireNumberReadsLeft(limits, userId);
        MonthDay day = birthdays.walkIn(c.shopId(), phone).orElse(null);
        State s = state(c.shopId(), phone);
        return new NumberState(s.state(), s.since(), Birthday.of(day), features.grow(c.shopId()) && whatsApp.live(),
                capUsedUp(c.shopId()));
    }

    /**
     * At most {@link #NUMBER_READS_PER_HOUR} number lookups an hour per person (Nikhil's F4), one count for
     * {@code POST /salon/walk-ins/number}, {@code POST /salon/loyalty/number} and {@code POST /salon/walk-ins/prices}
     * together: 429 TOO_MANY_REQUESTS with
     * Retry-After. Redis not answering: 503 SERVICE_BUSY with Retry-After, never let through (a number's state is
     * what a script would be after; the counter's screens wait and try again).
     */
    public static void requireNumberReadsLeft(in.apnidukan.common.security.RateLimiter limits, UUID person) {
        String key = NUMBER_READS + person;
        boolean allowed;
        try {
            allowed = limits.tryHit(key, NUMBER_READS_PER_HOUR, java.time.Duration.ofHours(1));
        } catch (org.springframework.dao.DataAccessException redisDown) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                    "We're having a short problem. Try again in a few seconds.").retryAfter(5);
        }
        if (!allowed) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                    "Too many numbers looked up in the last hour. Please try again a little later.")
                    .retryAfter(limits.secondsLeft(key));
        }
    }

    /**
     * The number's state here. STOPPED only where the number really came (a completed walk-in of it at this salon):
     * elsewhere a STOP is NO, without since, so typing numbers at one salon never tells who stopped WhatsApp (Nikhil's
     * F4), not even after adding a walk-in with the number and cancelling it (N5).
     */
    private State state(UUID shopId, String phone) {
        java.util.Optional<Instant> stopped = optOuts.stoppedAt(phone);
        if (stopped.isPresent() && !customers.completedWalkIn(shopId, phone)) {
            return new State("NO", null);
        }
        if (stopped.isPresent()) {
            return new State("STOPPED", stopped.get());
        }
        return customers.whatsAppYesOf(shopId, phone)
                .map(y -> new State(y.birthdays() ? "YES" : "YES_OLD_WORDS", y.at()))
                .orElse(new State("NO", null));
    }

    private Boolean capUsedUp(UUID shopId) {
        WalkInWhatsApp.MonthView m = whatsApp.month(shopId);
        return m.cap() == 0 ? null : m.used() >= m.cap();
    }

    /**
     * A customer's WhatsApp and birthday rows on their page (owner and helpers).
     * @param whatsApp       a walk-in's state (as NumberState); null for an online customer or a walk-in without a
     *                       number (C09)
     * @param birthday       a walk-in's birthday at this salon, or an online customer's own (only for a Grow or Pro
     *                       salon they completed a visit at in the last 12 months: shown with one line, wished in the
     *                       app); null when none or not shown
     * @param online         the birthday is the customer's own, typed in the customer app (read-only here)
     * @param wishedOn       when this salon last wished them (only shown once a wish went); null when never
     * @param canAddBirthday a walk-in with a yes under the current words and no birthday yet (C06 otherwise), while
     *                       WhatsApp is set up (its wish goes on WhatsApp; Deepak 3)
     * @param since          when the yes (or the STOP) was given; null otherwise
     */
    public record CustomerRows(String whatsApp, Instant since, Birthday birthday, boolean online, Instant wishedOn,
                               boolean canAddBirthday) {
    }

    @Transactional(readOnly = true)
    public CustomerRows customer(UUID userId, UUID customerRef) {
        Caller c = access.ownerOrHelper(userId);
        CustomerStore.Key key = customers.key(c.shopId(), customerRef).orElseThrow(SalonWhatsApp::noCustomer);
        boolean grow = features.grow(c.shopId());
        if (key.customerId() != null) {
            boolean recent = grow && customers.visitedSince(c.shopId(), key.customerId(),
                    clock.instant().minus(java.time.Duration.ofDays(365)));
            // An online customer's own birthday: the owner only, as their number (Nikhil's F5b)
            MonthDay own = recent && c.isOwner() ? birthdays.user(key.customerId()).orElse(null) : null;
            return new CustomerRows(null, null, Birthday.of(own), own != null,
                    own == null ? null : birthdays.lastWished(c.shopId(), "U" + key.customerId()), false);
        }
        if (key.phone() == null) {
            return new CustomerRows(null, null, null, false, null, false);
        }
        State state = state(c.shopId(), key.phone());
        MonthDay day = birthdays.walkIn(c.shopId(), key.phone()).orElse(null);
        return new CustomerRows(state.state(), state.since(), Birthday.of(day), false,
                birthdays.lastWished(c.shopId(), "P" + key.phone()),
                grow && "YES".equals(state.state()) && day == null && whatsApp.live());
    }

    /**
     * Adds (or changes) a walk-in customer's birthday from their page: only with a yes under the current words (409
     * BIRTHDAY_NEEDS_YES otherwise), on Grow or Pro (409 PLAN_FEATURE). 400 VALIDATION_FAILED for a day the month
     * doesn't have.
     */
    @Transactional
    public CustomerRows addBirthday(UUID userId, UUID customerRef, Integer month, Integer day) {
        Caller c = access.ownerOrHelper(userId);
        MonthDay d = SalonDayService.birthday(month, day);
        if (d == null) {
            throw SalonCalendar.invalid("birthdayMonth", "is needed, with birthdayDay");
        }
        CustomerStore.Key key = customers.key(c.shopId(), customerRef).orElseThrow(SalonWhatsApp::noCustomer);
        if (!features.grow(c.shopId())) {
            throw planFeature();
        }
        if (key.phone() == null || !"YES".equals(state(c.shopId(), key.phone()).state())) {
            throw new ApiException(HttpStatus.CONFLICT, "BIRTHDAY_NEEDS_YES",
                    "A birthday can be kept only for a number that said yes to WhatsApp from Clozest for this salon.");
        }
        birthdays.saveWalkIn(c.shopId(), key.phone(), d, c.userId(), clock.instant());
        return customer(userId, customerRef);
    }

    /** Removes a walk-in customer's birthday at once (owner and helpers). */
    @Transactional
    public CustomerRows removeBirthday(UUID userId, UUID customerRef) {
        Caller c = access.ownerOrHelper(userId);
        CustomerStore.Key key = customers.key(c.shopId(), customerRef).orElseThrow(SalonWhatsApp::noCustomer);
        if (key.phone() != null) {
            birthdays.deleteWalkIn(c.shopId(), key.phone());
        }
        return customer(userId, customerRef);
    }

    /** This month's WhatsApp messages and the plan's cap (Subscription, S01 to S03). */
    @Transactional(readOnly = true)
    public WalkInWhatsApp.MonthView month(UUID userId) {
        Caller c = access.caller(userId);
        return whatsApp.month(c.shopId());
    }

    // ---------- the customer app: their own birthday ----------

    /** The customer's own birthday (customer app profile), or null. */
    @Transactional(readOnly = true)
    public Birthday myBirthday(UUID userId) {
        return Birthday.of(birthdays.user(userId).orElse(null));
    }

    @Transactional
    public Birthday setMyBirthday(UUID userId, Integer month, Integer day) {
        MonthDay d = SalonDayService.birthday(month, day);
        if (d == null) {
            throw SalonCalendar.invalid("month", "is needed, with day");
        }
        birthdays.saveUser(userId, d, clock.instant());
        return Birthday.of(d);
    }

    /** Removing it is the withdrawal (DPDP s. 6(4)): gone at once. */
    @Transactional
    public void removeMyBirthday(UUID userId) {
        birthdays.deleteUser(userId);
    }

    static ApiException noCustomer() {
        return new ApiException(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "This customer isn't on your list.");
    }

    static ApiException planFeature() {
        return new ApiException(HttpStatus.CONFLICT, "PLAN_FEATURE", "This is part of Clozest Grow and Pro.");
    }
}

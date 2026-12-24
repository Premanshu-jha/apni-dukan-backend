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
import java.util.Map;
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
    private final NumberReads numberReads;
    private final Clock clock;
    private final in.apnidukan.salon.repo.SalonMessageLineStore lines;

    public SalonWhatsApp(SalonAccess access, CustomerStore customers, BirthdayStore birthdays,
                         in.apnidukan.common.context.WhatsAppOptOuts optOuts, WalkInWhatsApp whatsApp,
                         SalonFeatures features, NumberReads numberReads, Clock clock,
                         in.apnidukan.salon.repo.SalonMessageLineStore lines) {
        this.lines = lines;
        this.numberReads = numberReads;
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
     * @param whatsApp     YES (a yes under the current words, the thank-you: no tick, W12/W14), YES_OLD_WORDS (a yes
     *                     under older words, which cover nothing that goes on WhatsApp now: the normal tick shows,
     *                     W13), STOPPED (replied STOP: one line, no tick, W05), NO (no yes at this salon: the normal
     *                     tick, W01; a yes at another salon counts only there)
     * @param birthday     always null since 21 Dec 2026 (walk-ins' birthdays aren't kept)
     * @param available    WhatsApp is set up (Deepak 3), on every plan (the thank-you): false before it is set up, where
     *                     the tick and its WhatsApp lines aren't shown
     * @param capUsedUp    always null since 21 Dec 2026: there is no monthly count (W04's line goes)t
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
        return numberState(userId, typed, in.apnidukan.salon.repo.CustomerStore.WORDS_CURRENT);
    }

    /**
     * As above, for an app that shows the tick's words {@code waWords}: the tick is offered (available) only with words
     * that cover the thank-you (today's, or those of 21 Dec 2026), so an older partner app never promises reminders and birthday wishes that don't go any more (Sneha's M5).
     */
    @Transactional(readOnly = true)
    public NumberState numberState(UUID userId, String typed, String waWords) {
        Caller c = access.walkIns(userId);
        String phone = SalonDayService.walkInPhone(typed);
        numberReads.require(userId, typed);   // 120 distinct numbers an hour, with the loyalty number and the prices
        State s = state(c.shopId(), phone);
        return new NumberState(s.state(), s.since(), null,
                whatsApp.live() && waWords != null && in.apnidukan.salon.repo.CustomerStore.WORDS_THANK_YOU.contains(waWords),
                null);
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
                .map(y -> new State(y.thankYou() ? "YES" : "YES_OLD_WORDS", y.at()))
                .orElse(new State("NO", null));
    }

    /**
     * A customer's WhatsApp and birthday rows on their page (owner and helpers).
     * @param whatsApp       a walk-in's state (as NumberState); null for an online customer or a walk-in without a
     *                       number (C09)
     * @param birthday       an online customer's own (only for a Grow or Pro salon they completed a visit at in the
     *                       last 12 months: shown with one line, wished in the app); null when none or not shown, and
     *                       for every walk-in since 21 Dec 2026
     * @param online         the birthday is the customer's own, typed in the customer app (read-only here)
     * @param wishedOn       always null (kept for older apps): beside a birthday that is over, no date would show that
     *                       this customer stopped the salon's messages
     * @param canAddBirthday always false since 21 Dec 2026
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
                    null, false);
        }
        if (key.phone() == null) {
            return new CustomerRows(null, null, null, false, null, false);
        }
        State state = state(c.shopId(), key.phone());
        return new CustomerRows(state.state(), state.since(), null, false, null, false);
    }

    /**
     * Adding a walk-in customer's birthday: 409 BIRTHDAY_NOT_KEPT since 21 Dec 2026 (no wish goes on WhatsApp, so it
     * isn't kept: DPDP s. 8(7)). Kept as an endpoint so older apps get a clear answer.
     */
    @Transactional(readOnly = true)
    public CustomerRows addBirthday(UUID userId, UUID customerRef, Integer month, Integer day) {
        access.ownerOrHelper(userId);
        throw new ApiException(HttpStatus.CONFLICT, "BIRTHDAY_NOT_KEPT", "Walk-ins' birthdays aren't kept any more. "
                + "Customers who use the Clozest app add their own, and get the salon's wish there.");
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

    /** This month's WhatsApp thank-yous (Subscription's line); no monthly count since 21 Dec 2026 (cap 0). */
    @Transactional(readOnly = true)
    public WalkInWhatsApp.MonthView month(UUID userId) {
        Caller c = access.caller(userId);
        return whatsApp.month(c.shopId());
    }

    // ---------- the salon's own line in its in-app messages ----------

    /** A salon's line is at most this long (letters, any script). */
    static final int LINE_MAX = 100;

    /**
     * The salon's own line in its in-app come-back reminder and birthday wish; null for none.
     * @param plan the salon's plan has these messages (Grow and Pro): otherwise the lines are kept but not used
     */
    public record MessageLines(String comeBack, String birthday, boolean plan) {
    }

    /** The salon's lines (owner and helpers). */
    @Transactional(readOnly = true)
    public MessageLines messageLines(UUID userId) {
        Caller c = access.ownerOrHelper(userId);
        java.util.Map<String, String> mine = lines.of(c.shopId());
        return new MessageLines(mine.get(in.apnidukan.salon.repo.SalonMessageLineStore.COME_BACK),
                mine.get(in.apnidukan.salon.repo.SalonMessageLineStore.BIRTHDAY), features.grow(c.shopId()));
    }

    /**
     * Sets the salon's lines (owner, Grow and Pro: 409 PLAN_FEATURE otherwise; removing them, any plan): a field left out
     * stays, an empty one removes the line. Each is used from the next message that goes, also those already waiting. 400 VALIDATION_FAILED
     * naming the field for more than {@value #LINE_MAX} characters, a line break, a hidden or direction-changing
     * character, a link, or a run of 6 or more digits (a phone number); 400 LINE_PRICE (details.field) for a price or a discount.
     */
    @Transactional
    public MessageLines setMessageLines(UUID userId, String comeBack, String birthday) {
        Caller c = access.owner(userId);
        // Removing a line works on any plan (Neha's N1: a line set in the trial can be taken off on Start); setting one
        // is Grow and Pro
        boolean onlyRemoving = (comeBack == null || comeBack.isBlank()) && (birthday == null || birthday.isBlank());
        if (!onlyRemoving && !features.grow(c.shopId())) {
            throw planFeature();
        }
        java.time.Instant now = clock.instant();
        if (comeBack != null) {
            lines.put(c.shopId(), in.apnidukan.salon.repo.SalonMessageLineStore.COME_BACK, line("comeBack", comeBack),
                    c.userId(), now);
        }
        if (birthday != null) {
            lines.put(c.shopId(), in.apnidukan.salon.repo.SalonMessageLineStore.BIRTHDAY, line("birthday", birthday),
                    c.userId(), now);
        }
        return messageLines(userId);
    }

    /** A line as kept: null for an empty one (removed); 400 naming {@code field} for one a message mustn't carry. */
    static String line(String field, String typed) {
        if (typed.isBlank()) {
            return null;
        }
        if (typed.chars().anyMatch(ch -> ch == '\n' || ch == '\r' || ch == 0x2028 || ch == 0x2029 || ch == 0x85)) {
            throw SalonCalendar.invalid(field, "must be one line");
        }
        String clean = in.apnidukan.common.text.TextCleaner.clean(
                new in.apnidukan.common.text.TextCleaner.TextField(field, 1, LINE_MAX), typed);
        if (in.apnidukan.common.notify.LockScreenName.hasLink(clean)) {
            throw SalonCalendar.invalid(field, "can't have a link or a web or email address");
        }
        if (in.apnidukan.salon.domain.PriceWords.in(clean)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "LINE_PRICE", "Prices and discounts go in Offers, not in this line.",
                    Map.of("field", field, field, "can't have a price or a discount"));   // the second: apps from before
        }
        if (WalkInWhatsApp.SIX_DIGITS.matcher(clean).find()) {   // the WhatsApp values' check: 98765/43210 too
            throw SalonCalendar.invalid(field, "can't have a phone number or 6 or more digits");
        }
        return clean;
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

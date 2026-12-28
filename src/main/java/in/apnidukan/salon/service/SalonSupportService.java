package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.common.text.TextCleaner;
import in.apnidukan.common.text.TextCleaner.TextField;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.StrikeStore;
import in.apnidukan.salon.repo.StrikeStore.Strike;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Apni Dukan support (users.admin) helping a customer who says a strike was unfair: see the customer's strikes
 * and whether booking is blocked, and take one back (logged in the booking's history with the reason).
 * Like the shop pages, the admin flag is checked again in the database (404 for anyone else). And M11: support
 * finds the salons holding a walk-in's number and deletes it there (support people and super admins only).
 */
@Service
public class SalonSupportService {

    static final TextField REASON = new TextField("reason", 2, 200);

    private final UserDirectory users;
    private final StrikeStore strikes;
    private final AppointmentStore appointments;
    private final ShopDirectory shops;
    private final in.apnidukan.salon.repo.CustomerStore customers;
    private final in.apnidukan.salon.repo.BirthdayStore birthdays;
    private final in.apnidukan.salon.repo.WalkInWhatsAppStore messages;
    private final RateLimiter limits;
    private final in.apnidukan.salon.repo.SupportLog log;
    private final in.apnidukan.salon.repo.LoyaltyStore loyalty;
    private final Clock clock;
    private final SalonNotices notices;
    /** H3 and M7: the super admins are emailed when one person looks up or deletes many walk-in numbers. */
    private final in.apnidukan.common.notify.SecurityAlerts alerts;

    /** Walk-in number lookups one support person may make in an hour (M11: a few a day are expected). */
    static final int LOOKUPS_PER_HOUR = 30;
    /** Salons a lookup lists at most (a number at more is a sign of misuse: support asks the team). */
    static final int LOOKUP_SALONS = 50;
    /** M7: the super admins are told when one person goes past this many lookups in an hour (once per hour). */
    static final int LOOKUP_ALERT_OVER = 20;
    /** M7: and when one person deletes this many walk-in numbers within an hour (a delete can't be undone). */
    static final int DELETE_ALERT_AT = 3;

    /** MSG91's STOP/START words and Meta's user ids of a number (the helpdesk module's). */
    private final in.apnidukan.common.context.WhatsAppNumbers numbers;
    private final BookingPauses pauses;

    public SalonSupportService(UserDirectory users, StrikeStore strikes, AppointmentStore appointments,
                               ShopDirectory shops, in.apnidukan.salon.repo.CustomerStore customers,
                               in.apnidukan.salon.repo.BirthdayStore birthdays,
                               in.apnidukan.salon.repo.WalkInWhatsAppStore messages, RateLimiter limits,
                               in.apnidukan.salon.repo.SupportLog log,
                               in.apnidukan.salon.repo.LoyaltyStore loyalty, Clock clock, SalonNotices notices,
                               in.apnidukan.common.notify.SecurityAlerts alerts,
                               in.apnidukan.common.context.WhatsAppNumbers numbers, BookingPauses pauses) {
        this.pauses = pauses;
        this.alerts = alerts;
        this.notices = notices;
        this.numbers = numbers;
        this.loyalty = loyalty;
        this.limits = limits;
        this.log = log;
        this.customers = customers;
        this.birthdays = birthdays;
        this.messages = messages;
        this.users = users;
        this.strikes = strikes;
        this.appointments = appointments;
        this.shops = shops;
        this.clock = clock;
    }

    /**
     * @param blockedUntil while booking online is blocked for the customer: until when; else null
     * @param numberPaused it is, or longer, because of an account with this number that was deleted (its strikes aren't in the list)
     */
    public record CustomerStrikes(UUID customerId, Instant blockedUntil, List<StrikeView> strikes, boolean numberPaused) {

        public CustomerStrikes {
            strikes = List.copyOf(strikes);
        }

        @Override
        public List<StrikeView> strikes() {
            return List.copyOf(strikes);   // already immutable: the same list, no copying
        }
    }

    /** @param salonName the salon of the booking the strike came from */
    public record StrikeView(UUID appointmentId, String bookingNo, String salonName, String kind, Instant struckAt) {
    }

    /** A customer's strikes, by phone. 404 CUSTOMER_NOT_FOUND if nobody has that phone. */
    @Transactional(readOnly = true)
    public CustomerStrikes strikes(UUID adminId, String phone) {
        requireAdmin(adminId);
        UUID customer = users.findByPhone(phone).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "CUSTOMER_NOT_FOUND", "Nobody has an account with this phone."));
        Instant now = clock.instant();
        List<Strike> found = strikes.forCustomer(customer);
        // Every salon named in the list in one query
        Map<UUID, ShopCard> salons = shops.findAll(found.stream().map(Strike::shopId).collect(Collectors.toSet()));
        List<StrikeView> list = found.stream().map(s -> view(s, salons)).toList();
        Optional<Instant> until = BookingService.blockedUntil(list.stream().map(StrikeView::struckAt).toList(), now);
        Optional<Instant> number = pauses.ofNumber(users.normalizePhone(phone), now).filter(n -> until.isEmpty() || n.isAfter(until.get()));
        return new CustomerStrikes(customer, number.or(() -> until).orElse(null), list, number.isPresent());
    }

    /** Takes back the strike from this booking, and tells its customer. 404 STRIKE_NOT_FOUND if it has none. */
    @Transactional
    public void removeStrike(UUID adminId, UUID appointmentId, String reasonInput) {
        requireAdmin(adminId);
        String reason = TextCleaner.clean(REASON, reasonInput);
        if (!strikes.remove(appointmentId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "STRIKE_NOT_FOUND", "This booking has no strike.");
        }
        Instant now = clock.instant();
        appointments.event(appointmentId, now, adminId, "STRIKE_REMOVED", reason);
        appointments.find(appointmentId).filter(a -> a.customerId() != null).ifPresent(a -> shops.find(a.shopId()).ifPresent(salon ->
                notices.strikeRemoved(a, salon, now)));
    }

    /**
     * M11: the salons holding one walk-in number, so support can delete it where a walk-in asks without knowing the
     * salon (support people can't open salon pages). Support people and super admins (403 SUPPORT_ONLY otherwise,
     * field agents too); 400 INVALID_PHONE; at most {@link #LOOKUPS_PER_HOUR} an hour per person (429
     * TOO_MANY_REQUESTS; Redis not answering: 503 SERVICE_BUSY, never let through, as each lookup tells where a person
     * goes). An empty list when no salon has it. The number is never logged; each lookup goes in the team's change log
     * (admin_events WALK_IN_NUMBER_LOOKUP: who, when, how many salons), as each delete does (WALK_IN_NUMBER_DELETED).
     */
    public List<SalonWithNumber> lookUpWalkInNumber(UUID adminId, String typed) {
        requireSupport(adminId);
        String phone = SalonDayService.walkInPhone(typed);
        requireLeft("walk-in-lookup:" + adminId, "Too many number lookups in the last hour. Please try again a little "
                + "later.");
        List<SalonWithNumber> found = customers.salonsWithNumber(phone, LOOKUP_SALONS).stream()
                .map(h -> new SalonWithNumber(h.shopId(), h.shopCode(), h.salonName(), h.walkIns(), h.birthday(),
                        h.loyalty()))
                .toList();
        // Who looked and how many salons came back; never the number or which salons
        log.record(adminId, "WALK_IN_NUMBER_LOOKUP", "salons found: " + found.size(), clock.instant());
        watch("alert-walk-in-lookups:" + adminId, LOOKUP_ALERT_OVER + 1, () -> alerts.send(
                in.apnidukan.common.notify.SecurityAlerts.Kind.WALK_IN_LOOKUPS,
                "many walk-in number lookups by " + nameOf(adminId),
                nameOf(adminId) + " has looked up more than " + LOOKUP_ALERT_OVER + " walk-in numbers within an hour "
                        + "(by " + alerts.now() + ", India time; the limit is " + LOOKUPS_PER_HOUR + " an hour). Each "
                        + "lookup shows which salons hold a person's number, so this many is unusual: support "
                        + "normally needs a few a day.\n\nAsk them what it was for. If it wasn't them, or it isn't "
                        + "right, remove them from the team on the admin website's Team page. Each lookup is in the "
                        + "team's change log (WALK_IN_NUMBER_LOOKUP), without the numbers."));
        return found;
    }

    /**
     * M11: a salon holding the walk-in number looked up.
     * @param walkIns  its walk-in rows for the number (0 when only a birthday or loyalty is kept)
     * @param birthday whether a birthday is kept for the number there
     * @param loyalty  whether loyalty visits or rewards are kept for the number there (Pro; the delete takes them)
     */
    public record SalonWithNumber(UUID shopId, long shopCode, String salonName, int walkIns, boolean birthday,
                                  boolean loyalty) {
    }

    /**
     * At most {@link #LOOKUPS_PER_HOUR} an hour per person under this key: 429 TOO_MANY_REQUESTS with Retry-After;
     * Redis not answering: 503 SERVICE_BUSY, never let through (each call tells or changes where a person goes).
     */
    private void requireLeft(String key, String message) {
        boolean allowed;
        try {
            allowed = limits.tryHit(key, LOOKUPS_PER_HOUR, java.time.Duration.ofHours(1));
        } catch (DataAccessException redisDown) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                    "We're having a short problem. Try again in a few seconds.").retryAfter(5);
        }
        if (!allowed) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", message)
                    .retryAfter(limits.secondsLeft(key));
        }
    }

    private void requireSupport(UUID adminId) {
        if (!users.teamRole(adminId).handlesTickets()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPPORT_ONLY", "Only support can do this.");
        }
    }

    /** What support's delete of one walk-in number took (M11). */
    public record NumberDeleted(int walkIns, boolean birthday) {
    }

    /**
     * M11: a walk-in wrote to us to remove their data: that salon's walk-in rows for the number, its birthday, its
     * come-back rows and waiting WhatsApp messages go. The STOP list stays (their own choice). Support people and
     * super admins (403 SUPPORT_ONLY otherwise); 400 INVALID_PHONE; 404 SHOP_NOT_FOUND.
     */
    @Transactional
    public NumberDeleted deleteWalkInNumber(UUID adminId, UUID shopId, String typed) {
        requireSupport(adminId);
        String phone = SalonDayService.walkInPhone(typed);
        if (shops.find(shopId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SHOP_NOT_FOUND", "No salon has this id.");
        }
        // As many deletes an hour as lookups (Nikhil's F5a), on its own count
        requireLeft("walk-in-delete:" + adminId, "Too many number deletes in the last hour. Please try again a little "
                + "later.");
        int rows = customers.deleteNumber(shopId, phone);   // with the walk-in's name on those visits (P1)
        boolean birthday = birthdays.deleteWalkIn(shopId, phone);
        birthdays.forgetWishes(shopId, phone);
        messages.deleteNumber(shopId, phone, clock.instant());
        loyalty.forgetAt(shopId, Loyalty.walkIn(phone));   // its loyalty visits and rewards held by the number
        if (!customers.heldAnywhere(phone)) {
            messages.forgetNoticed(phone);   // no salon holds it now: the first-notice record goes too
            messages.forgetDayPerson(phone, clock.instant());   // and its WhatsApp day count, STOP/START words and Meta's user id
            numbers.forget(phone);
        }
        // In the same transaction: who deleted, at which salon and how much; never the number
        log.record(adminId, "WALK_IN_NUMBER_DELETED", "salon: " + shopId + ", walk-in rows: " + rows + ", birthday: "
                + (birthday ? "yes" : "no"), clock.instant());
        watch("alert-walk-in-deletes:" + adminId, DELETE_ALERT_AT, () -> alerts.send(
                in.apnidukan.common.notify.SecurityAlerts.Kind.WALK_IN_DELETES,
                "walk-in numbers deleted in a burst by " + nameOf(adminId),
                nameOf(adminId) + " has deleted " + DELETE_ALERT_AT + " walk-in numbers from salons within an hour "
                        + "(by " + alerts.now() + ", India time). A delete takes the walk-in's number out of that "
                        + "salon for good, with the name on its visits, its birthday, loyalty and waiting messages; "
                        + "the visits themselves stay in the salon's history and counts. The backups only reach a few "
                        + "hours back.\n\n"
                        + "Ask them whether each was a walk-in's own request. If it wasn't them, remove them from "
                        + "the team on the admin website's Team page at once. Each delete is in the team's change log "
                        + "(WALK_IN_NUMBER_DELETED), without the numbers."));   // emailed once this delete commits
        return new NumberDeleted(rows, birthday);
    }

    /**
     * Counts one more under {@code key} (an hour from the first) and runs {@code alert} when the count reaches
     * {@code at}: once per hour per person, however many come after. Redis not answering: no alert (the lookup itself
     * is refused then; a delete still goes through and is in the change log).
     */
    private void watch(String key, int at, Runnable alert) {
        long count;
        try {
            count = limits.hit(key, java.time.Duration.ofHours(1));
        } catch (DataAccessException redisDown) {
            return;
        }
        if (count == at) {
            alert.run();
        }
    }

    /** A support person's name for the alerts (never their number). */
    private String nameOf(UUID adminId) {
        UserDirectory.Person person = users.find(List.of(adminId)).get(adminId);
        return person == null || person.name() == null || person.name().isBlank() ? "A support person"
                : person.name();
    }

    private static StrikeView view(Strike s, Map<UUID, ShopCard> salons) {
        ShopCard card = salons.get(s.shopId());
        String salon = card == null ? null : card.name();
        return new StrikeView(s.appointmentId(), s.bookingNo(), salon, s.kind().name(), s.struckAt());
    }

    /** Support is for super admins only (a field agent gets 403 SUPER_ADMIN_ONLY; anyone else 404). */
    private void requireAdmin(UUID userId) {
        TeamRole role = users.teamRole(userId);
        if (!role.onTeam()) {
            throw ApiException.notFound("Page");
        }
        if (role != TeamRole.SUPER_ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPER_ADMIN_ONLY", "Only a super admin can do this.");
        }
    }
}

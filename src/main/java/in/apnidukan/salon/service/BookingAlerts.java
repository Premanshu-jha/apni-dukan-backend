package in.apnidukan.salon.service;

import in.apnidukan.common.async.BackgroundTasks;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.ShopMemberships.Member;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Fate;
import in.apnidukan.common.notify.SecurityAlerts;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.UnreachedBookingViews.CustomerNumber;
import in.apnidukan.salon.api.UnreachedBookingViews.NotSending;
import in.apnidukan.salon.api.UnreachedBookingViews.Unreached;
import in.apnidukan.salon.api.UnreachedBookingViews.UnreachedBookings;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.SalonStaff;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.BookingAlertStore;
import in.apnidukan.salon.repo.BookingAlertStore.Missed;
import in.apnidukan.salon.repo.BookingAlertStore.Recent;
import in.apnidukan.salon.repo.BookingAlertStore.Watched;
import in.apnidukan.salon.repo.BookingAlertStore.Why;
import in.apnidukan.salon.repo.SalonStaffRepository;
import in.apnidukan.salon.repo.SupportLog;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * A new or moved online booking that reached no phone of its salon: our team is told (BookingAlertTeamWork, BookingAlertJob) and
 * calls, so that nobody stands at a door where nobody knew.
 *
 * <p>What we know is whether a push service took the message for one device of the owner, a helper or the barber. A phone that is silent,
 * off for days, or whose owner switched our notifications off in Android's own settings took it as far as we can tell.
 */
@Service
public class BookingAlerts {

    /** Refused or not sent so long: our team is told, though we go on trying (the next tries are 5 and 15 minutes later). */
    static final Duration TRY_FOR = Duration.ofMinutes(2);
    static final int LISTED = 50;
    static final int BATCH = 500;
    static final Duration KEEP = Duration.ofDays(45);
    /**
     * Within an hour so many salons refused by a push service, or so many of any kind that are more than one in {@link #ONE_IN} of the
     * bookings made: it is our side, and one message tells it. (Some salons are always without a phone that rings: with many salons a
     * number alone would be reached on every normal day.)
     */
    static final int REFUSED_SALONS = 3;
    static final int MANY_SALONS = 10;
    static final int ONE_IN = 4;
    /** This near its time a booking always rings by itself, whatever else is told. */
    static final Duration URGENT = Duration.ofHours(2);
    /** While nobody has called, it rings again so long before its time, unless it rang just before that. */
    static final Duration LAST_CALL = Duration.ofHours(1);
    private static final Duration JUST_RANG = Duration.ofMinutes(15);
    /** The customer's number is for a visit that is near: our team tells her not to set out. */
    static final Duration NUMBER_FROM = Duration.ofHours(3);
    static final int NUMBERS_PER_HOUR = 30;
    /** The super admins are told when one person looks at more than so many within {@link #A_DAY} (a few are expected). */
    static final int NUMBERS_ALERT_OVER = 10;
    static final Duration A_DAY = Duration.ofDays(1);
    static final Duration TOGETHER = Duration.ofHours(1);
    private static final LocalTime NIGHT = LocalTime.of(22, 0);
    private static final LocalTime MORNING = LocalTime.of(8, 0);

    private final BookingAlertStore store;
    private final Notifications notifications;
    private final BackgroundTasks background;
    private final SalonPageDesk desk;
    private final ShopDirectory shops;
    private final ShopMemberships memberships;
    private final UserDirectory users;
    private final PublicNumberRule numbers;
    private final WorkPhotoStore codes;
    private final AppointmentStore appointments;
    private final SalonStaffRepository staff;
    private final RateLimiter limits;
    private final SupportLog log;
    private final SecurityAlerts alerts;
    private final int numbersPerDay;
    private final Clock clock;

    BookingAlerts(BookingAlertStore store, Notifications notifications, BackgroundTasks background, SalonPageDesk desk, ShopDirectory shops,
                  @Lazy ShopMemberships memberships, UserDirectory users, PublicNumberRule numbers, WorkPhotoStore codes,
                  AppointmentStore appointments, SalonStaffRepository staff, RateLimiter limits, SupportLog log, SecurityAlerts alerts,
                  @Value("${app.unreached.customer-numbers-per-day:60}") int numbersPerDay, Clock clock) {
        this.alerts = alerts;
        this.numbersPerDay = numbersPerDay;
        this.limits = limits;
        this.log = log;
        this.store = store;
        this.notifications = notifications;
        this.background = background;
        this.desk = desk;
        this.shops = shops;
        this.memberships = memberships;
        this.users = users;
        this.numbers = numbers;
        this.codes = codes;
        this.appointments = appointments;
        this.staff = staff;
        this.clock = clock;
    }

    // ---------- did it arrive? ----------

    /** Every booking being watched, once. Every step is safe to repeat, so two servers at once do no harm. */
    void check(Instant now) {
        Watched after = null;
        List<Watched> page;
        do {
            page = store.toCheck(after, BATCH);
            if (page.isEmpty()) {
                return;
            }
            Map<UUID, Fate> fates = notifications.fates(page.stream().flatMap(w -> w.messageIds().stream()).toList(),
                    page.get(0).queuedAt().minus(Duration.ofMinutes(1)));
            List<Watched> reached = new ArrayList<>();
            List<Watched> noPhone = new ArrayList<>();
            List<Watched> refused = new ArrayList<>();
            List<Watched> trying = new ArrayList<>();
            for (Watched w : page) {
                Set<Fate> all = w.messageIds().stream().map(id -> fates.getOrDefault(id, Fate.NO_DEVICE)).collect(Collectors.toSet());
                if (all.contains(Fate.REACHED)) {
                    reached.add(w);
                } else if (!all.contains(Fate.WAITING)) {
                    (all.contains(Fate.REFUSED) ? refused : noPhone).add(w);
                } else if (!w.missed() && !now.isBefore(w.queuedAt().plus(TRY_FOR))) {
                    trying.add(w);
                }
            }
            store.reached(reached, now);
            store.missed(noPhone, Why.NO_PHONE, true, now);
            store.missed(refused, Why.NOT_SENT, true, now);
            store.missed(trying, Why.NOT_SENT, false, now);
            after = page.get(page.size() - 1);
        } while (page.size() == BATCH);
    }

    /**
     * These bookings are on a screen of somebody of the salon (the day of their date, or the coming bookings). Called while that answer is
     * read: one small read, and written in the background once it is over.
     */
    void shown(UUID shopId, Collection<UUID> bookingIds) {
        if (bookingIds.isEmpty()) {
            return;
        }
        Set<UUID> onScreen = new HashSet<>(bookingIds);
        List<Watched> unseen = store.unseen(shopId).stream().filter(w -> onScreen.contains(w.bookingId())).toList();
        if (unseen.isEmpty()) {
            return;
        }
        Runnable write = () -> background.runAlways("booking seen", () -> store.seen(unseen, now()));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    write.run();
                }
            });
        } else {
            write.run();
        }
    }

    // ---------- our team ----------

    /** Those to call about now: until the time is no longer kept. */
    List<Missed> waiting(Instant now, int most) {
        return store.missed(now.minus(SalonDayService.LATE_ALLOWANCE), most);
    }

    /**
     * What an hour's misses say about whose side it is.
     * @param refused one push service or more takes nothing: said once for all that were refused
     * @param all     so many salons, whatever the reason: said once for all
     */
    record Trouble(boolean refused, boolean all, Recent recent) {

        boolean any() {
            return refused || all;
        }

        /** Said by the message for all: until this is over, or its time is near. */
        boolean covers(Missed m, Instant now) {
            return !urgent(m, now) && (all || refused && m.why() == Why.NOT_SENT);
        }
    }

    Trouble trouble(Instant now) {
        Recent r = store.recent(now.minus(TOGETHER));
        return new Trouble(r.refusedSalons() >= REFUSED_SALONS, r.salons() >= MANY_SALONS && r.bookings() * ONE_IN > store.booked(now.minus(
                TOGETHER)), r);
    }

    static boolean urgent(Missed m, Instant now) {
        return m.startsAt().isBefore(now.plus(URGENT));
    }

    /** The latest moment up to now at which our team is told of it; null: not yet. */
    static Instant rang(Missed m, Instant now) {
        Instant first = ringsFrom(m);
        Instant last = m.startsAt().minus(LAST_CALL);
        if (!now.isBefore(last) && last.isAfter(first.plus(JUST_RANG))) {
            return last;
        }
        return now.isBefore(first) ? null : first;
    }

    /** At night nobody can call a salon: it waits until 8, or an hour before the booking. */
    static Instant ringsFrom(Missed m) {
        ZonedDateTime since = m.since().atZone(in.apnidukan.salon.domain.SalonTime.ZONE);
        LocalTime t = since.toLocalTime();
        if (!t.isBefore(MORNING) && t.isBefore(NIGHT)) {
            return m.since();
        }
        Instant morning = (t.isBefore(MORNING) ? since : since.plusDays(1)).with(MORNING).toInstant();
        Instant before = m.startsAt().minus(Duration.ofHours(1));
        return before.isBefore(morning) ? before : morning;
    }

    @Transactional(readOnly = true)
    public UnreachedBookings list(UUID adminId) {
        desk.requireSupport(adminId);
        Instant now = now();
        List<Missed> all = waiting(now, LISTED + 1);
        List<Missed> shown = all.subList(0, Math.min(LISTED, all.size()));
        Set<UUID> shopIds = shown.stream().map(Missed::shopId).collect(Collectors.toSet());
        Map<UUID, ShopCard> cards = shopIds.isEmpty() ? Map.of() : shops.findAll(shopIds);
        Map<UUID, Long> shopCodes = shopIds.isEmpty() ? Map.of() : codes.shopCodes(shopIds);
        Map<UUID, UUID> owners = new HashMap<>();
        Map<UUID, String> publicNumbers = new HashMap<>();
        for (UUID shop : shopIds) {
            memberships.members(shop).stream().filter(m -> "OWNER".equals(m.role())).findFirst().map(Member::userId)
                    .ifPresent(o -> owners.put(shop, o));
            publicNumbers.put(shop, numbers.shown(shop));
        }
        Set<UUID> ids = new HashSet<>(owners.values());
        shown.forEach(m -> ids.add(m.customerId()));
        Map<UUID, Person> people = ids.isEmpty() ? Map.of() : users.find(ids);
        Map<UUID, List<BookedService>> services = appointments.services(shown.stream().map(Missed::bookingId).toList());
        Map<UUID, String> barbers = staff.findAllById(shown.stream().map(Missed::staffId).filter(Objects::nonNull).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(SalonStaff::getId, SalonStaff::getName));
        Trouble t = trouble(now);
        return new UnreachedBookings(shown.stream().filter(m -> cards.containsKey(m.shopId())).map(m -> {
            ShopCard salon = cards.get(m.shopId());
            Person owner = owners.containsKey(m.shopId()) ? people.get(owners.get(m.shopId())) : null;
            return new Unreached(m.bookingId(), m.shopId(), shopCodes.getOrDefault(m.shopId(), 0L), salon.name(), salon.area(), salon.city(),
                    publicNumbers.get(m.shopId()), owner == null ? null : owner.name(), owner == null ? null : owner.phone(), m.bookingNo(),
                    m.startsAt(), services.getOrDefault(m.bookingId(), List.of()).stream().map(BookedService::name).toList(),
                    barbers.get(m.staffId()), firstName(people.get(m.customerId())), m.bookedAt(), m.moved(), m.why(), m.since());
        }).toList(), all.size() > LISTED, t.any() ? new NotSending(t.recent().salons(), t.recent().bookings()) : null);
    }

    /** "Called": these bookings leave everybody's list. One that left it already stays as it was. */
    @Transactional
    public UnreachedBookings called(UUID adminId, List<UUID> bookingIds) {
        desk.requireSupport(adminId);
        store.called(bookingIds, adminId, now());
        return list(adminId);
    }

    /**
     * "Nobody answers": the number of the customer of a booking on this list that is near, so our team can say that the salon doesn't know
     * of it. Every look is in the team's change log and in the booking's own history; at most {@link #NUMBERS_PER_HOUR} an hour and
     * app.unreached.customer-numbers-per-day in 24 hours for one person, and the super admins hear of one who looks at many (Nikhil's N1:
     * on a day when no message arrives, every booking is on this list).
     */
    @Transactional
    public CustomerNumber customerNumber(UUID adminId, UUID bookingId) {
        desk.requireSupport(adminId);
        Instant now = now();
        BookingAlertStore.Waiting w = store.waiting(bookingId, now.minus(SalonDayService.LATE_ALLOWANCE)).orElseThrow(() -> new ApiException(
                HttpStatus.CONFLICT, "NOT_WAITING", "This booking isn't on the list any more."));
        Instant from = w.startsAt().minus(NUMBER_FROM);
        if (now.isBefore(from)) {
            throw new ApiException(HttpStatus.CONFLICT, "TOO_EARLY", "The customer's number is shown from 3 hours before the visit. Try the salon "
                    + "again until then.", Map.of("from", from.toString()));
        }
        requireLeft(adminId);
        Person customer = users.find(Set.of(w.customerId())).get(w.customerId());
        if (customer == null || customer.phone() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_WAITING", "This booking isn't on the list any more.");
        }
        log.record(adminId, "CUSTOMER_NUMBER_SHOWN", "a booking that reached nobody at the salon", now);
        appointments.event(bookingId, now, adminId, "NUMBER_SHOWN", "nobody at the salon answered our team");
        return new CustomerNumber(firstName(customer), customer.phone());
    }

    private void requireLeft(UUID adminId) {
        String key = "unreached-number:" + adminId;
        String dayKey = "unreached-number-day:" + adminId;
        boolean allowed;
        String toldKey = "unreached-number-told:" + adminId;
        long today = 0;
        boolean tell = false;
        try {
            allowed = limits.tryHit(key, NUMBERS_PER_HOUR, Duration.ofHours(1));
            if (allowed) {
                today = limits.hit(dayKey, A_DAY);
                if (today >= Math.min(NUMBERS_ALERT_OVER + 1, numbersPerDay) && today <= numbersPerDay) {
                    // Once in those 24 hours, with the first look that is saved (Nikhil's N10): the 11th, or a later one
                    tell = limits.tryHit(toldKey, 1, Duration.ofSeconds(limits.secondsLeft(dayKey)));
                    giveBackUnlessSaved(toldKey, tell);
                }
            }
        } catch (DataAccessException redisDown) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY", "We're having a short problem. Try again in a few seconds.")
                    .retryAfter(5);
        }
        if (!allowed) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", "Too many numbers in the last hour. Please try again a "
                    + "little later.").retryAfter(limits.secondsLeft(key));
        }
        if (today > numbersPerDay) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", "You have looked at as many customers' numbers as one person "
                    + "may in a day. Ask somebody else on the team.").retryAfter(limits.secondsLeft(dayKey));
        }
        if (tell) {   // sent once this look is saved
            Person who = users.find(Set.of(adminId)).get(adminId);
            String name = who == null || who.name() == null || who.name().isBlank() ? "A support person" : who.name();
            alerts.send(SecurityAlerts.Kind.CUSTOMER_NUMBERS, "many customers' numbers looked at by " + name, name + " has looked at " + today
                    + " customers' numbers within 24 hours (by " + alerts.now() + ", India time; the limit is " + numbersPerDay + "). The button "
                    + "\"Nobody answers\" shows the number of a customer whose salon knows nothing of the booking, and a few a day are normal. "
                    + "More are to be expected only on a day when our messages don't arrive.\n\nAsk them which salons they called first. If it wasn't "
                    + "them, or it isn't right, remove them from the team on the admin website's Team page. Each look is in the team's change log "
                    + "(CUSTOMER_NUMBER_SHOWN) and in the booking's history, without the number.");
        }
    }

    /** The mark "told" stands only if this look told them and is saved; otherwise the next look tells. */
    private void giveBackUnlessSaved(String toldKey, boolean told) {
        if (!told) {
            limits.giveBack(toldKey);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    limits.giveBack(toldKey);
                }
            }
        });
    }

    private static String firstName(Person p) {
        return p == null || p.name() == null || p.name().isBlank() ? null : p.name().strip().split("\\s+")[0];
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

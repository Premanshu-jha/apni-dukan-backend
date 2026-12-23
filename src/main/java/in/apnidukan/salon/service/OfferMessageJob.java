package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.common.notify.MessageText;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.DayLoad;
import in.apnidukan.salon.domain.Interval;
import in.apnidukan.salon.domain.OfferMessageHours;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.OfferMessageStore;
import in.apnidukan.salon.repo.OfferMessageStore.Due;
import in.apnidukan.salon.repo.SalonOfferStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Sends offers' messages: every 20 seconds between 9:00 and 20:35 India time, those that are due (publishing only notes
 * when, SalonOfferService). Each offer is looked at again as it goes: still running, its salon live and taking bookings, a
 * time free in it, and something in it really lower; otherwise nothing goes (a paused salon's waits for the pause to
 * end). Then the salon's past customers whose turn it is get it, their turn for the week taken in the same transaction
 * (OfferMessageStore.claim), so nobody gets two, and an offer that didn't go used up nobody's.
 *
 * <p>Many at once (every offer held for 9:00): at most app.offers.messages-per-round (600) a round, up to
 * {@value #SLICE} of one offer at a time, salons taking turns. That is below what NotificationSendJob gets through, so
 * messages about bookings, which it also takes first, never wait behind a morning's offers.
 */
@Component
public class OfferMessageJob {

    private static final Logger log = LoggerFactory.getLogger(OfferMessageJob.class);

    static final int SLICE = 200;
    private static final Duration MAX_ROUND = Duration.ofMinutes(5);
    /** A round starts no new slice after this long, inside its lease. */
    private static final Duration WORK_FOR = Duration.ofMinutes(4);
    /** Turns that are over, deleted a round at most. */
    private static final int FORGET = 1_000;

    private final OfferMessageStore messages;
    private final SalonOfferStore offers;
    private final SalonSetups setups;
    private final SalonCalendar calendar;
    private final ShopDirectory shops;
    private final Notifications notifications;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final int perRound;
    private final boolean enabled;

    public OfferMessageJob(OfferMessageStore messages, SalonOfferStore offers, SalonSetups setups,
                           SalonCalendar calendar, ShopDirectory shops, Notifications notifications, JobLeases leases,
                           LongStatements statements, Clock clock,
                           @Value("${app.offers.messages-per-round:600}") int perRound,
                           @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.messages = messages;
        this.offers = offers;
        this.setups = setups;
        this.calendar = calendar;
        this.shops = shops;
        this.notifications = notifications;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.perRound = Math.max(1, perRound);   // 0 would never send any
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 20_000, initialDelay = 20_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("offer-messages", MAX_ROUND, this::runOnce);
        }
    }

    /** One round; returns how many messages it queued. Tests call it. */
    public int runOnce() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        statements.run(() -> messages.forgetOld(day(now), FORGET));
        if (!OfferMessageHours.open(now)) {
            return 0;
        }
        long stopAt = System.nanoTime() + WORK_FOR.toNanos();
        int left = perRound;
        List<Due> due = messages.due(now, perRound);
        while (!due.isEmpty()) {
            List<Due> more = new ArrayList<>();
            for (Due d : due) {
                if (left <= 0 || System.nanoTime() - stopAt >= 0) {
                    return sent(perRound - left);
                }
                int most = Math.min(SLICE, left);
                int told = slice(d, now, most);
                left -= told;
                if (told == most) {
                    more.add(d);
                }
            }
            due = more;
        }
        return sent(perRound - left);
    }

    private static int sent(int n) {
        if (n > 0) {
            log.info("Queued {} offer messages", n);
        }
        return n;
    }

    private int slice(Due d, Instant now, int most) {
        try {
            return statements.run(() -> tell(d, now, most));
        } catch (DataAccessException e) {
            // A busy salon: still due, the next round tries it again
            log.warn("Offer {}'s message waits: {}", d.offerId(), e.getClass().getSimpleName());
            return 0;
        }
    }

    /** Tells up to {@code most} people, in one transaction under the offer's lock (as ending it takes); how many. */
    private int tell(Due d, Instant now, int most) {
        SalonOffer offer = offers.lock(d.shopId(), d.offerId()).orElseThrow();
        if (!messages.stillDue(offer.id(), now)) {
            return 0;   // ended a moment ago
        }
        Optional<ShopCard> salon = shops.find(d.shopId()).filter(s -> "APPROVED".equals(s.status()));
        if (salon.isEmpty() || offer.ended()) {
            return finish(offer.id());
        }
        SalonSetups.Current current = setups.current(d.shopId());
        if (current.pausedAt(now)) {
            messages.postpone(offer.id(), OfferMessageHours.next(current.pausedUntil()));
            return 0;
        }
        List<BookedService> lower = lower(offer, current.setup());
        if (current.lapsedAt(now) || lower.isEmpty() || !timeFree(offer, lower, current, now)) {
            return finish(offer.id());
        }
        List<UUID> to = messages.claim(d.shopId(), day(now), most);
        if (!to.isEmpty()) {
            Notifications.Text text = OfferMessage.of(SalonOfferService.TYPE, salon.get().name(), lower, offer);
            String title = MessageText.cut(OfferMessage.englishTitle(text), MessageText.MAX_TITLE);
            String body = MessageText.cut(OfferMessage.englishBody(text), MessageText.MAX_BODY);
            String url = "/salons/" + d.shopId() + "?offer=" + offer.id();
            notifications.queueAll(to.stream().map(u -> new Notice(u, SalonOfferService.TYPE, offer.id(), now, title,
                    body, url, Map.of()).in(text.key(), text.values())).toList());
            messages.told(offer.id(), to.size(), now);
        }
        if (to.size() < most) {
            finish(offer.id());
        }
        return to.size();
    }

    /** Nothing more of it goes. Returns 0. */
    private int finish(UUID offerId) {
        messages.finish(offerId).ifPresent(told -> offers.setNotified(offerId, told));
        return 0;
    }

    /** The services customers can book that are really lower in this offer, in the salon's order. */
    static List<BookedService> lower(SalonOffer offer, SalonSetups.Setup setup) {
        return setup.bookable().stream().filter(s -> offer.covers(s.serviceId())).map(offer::line)
                .filter(BookedService::reallyLower).toList();
    }

    /**
     * Whether one of these services can still be booked inside the offer: a start free with somebody who does it. An
     * offer that goes on after the last day customers can book now has times nobody can have taken.
     */
    private boolean timeFree(SalonOffer offer, List<BookedService> lower, SalonSetups.Current current, Instant now) {
        Interval window = calendar.window(current.setup(), now);
        if (!Availability.dayStart(offer.endsOn()).isBefore(window.end())) {
            return true;
        }
        Set<UUID> ids = new HashSet<>();
        lower.forEach(s -> ids.add(s.serviceId()));
        List<SalonSetups.Barber> barbers = current.setup().barbers().stream()
                .filter(b -> b.serviceIds().stream().anyMatch(ids::contains)).toList();
        LocalDate today = day(now);
        for (LocalDate d = offer.startsOn().isAfter(today) ? offer.startsOn() : today; !d.isAfter(offer.endsOn());
             d = d.plusDays(1)) {
            Instant midnight = Availability.dayStart(d);
            Instant from = later(window.start(), offer.fromMin() == null ? midnight
                    : midnight.plusSeconds(60L * offer.fromMin()));
            Instant until = offer.toMin() == null ? Availability.dayStart(d.plusDays(1))
                    : midnight.plusSeconds(60L * offer.toMin());
            List<DayLoad.Chair> chairs = calendar.setupDays(current, barbers, d).stream().map(day -> new DayLoad.Chair(
                    day, shortest(barbers, day.staffId(), lower))).toList();
            if (DayLoad.of(chairs, from, until).map(DayLoad.Result::firstFree).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private static Duration shortest(List<SalonSetups.Barber> barbers, UUID staffId, List<BookedService> lower) {
        Set<UUID> does = barbers.stream().filter(b -> b.id().equals(staffId)).findFirst().orElseThrow().serviceIds();
        return Duration.ofMinutes(lower.stream().filter(s -> does.contains(s.serviceId()))
                .mapToInt(BookedService::durationMin).min().orElseThrow());
    }

    private static Instant later(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static LocalDate day(Instant now) {
        return LocalDate.ofInstant(now, SalonTime.ZONE);
    }
}

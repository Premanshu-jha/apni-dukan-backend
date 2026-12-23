package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.salon.api.SalonOfferRequests.NewOffer;
import in.apnidukan.salon.api.SalonOfferResponses.Few;
import in.apnidukan.salon.api.SalonOfferResponses.MessagePlan;
import in.apnidukan.salon.api.SalonOfferResponses.MessageState;
import in.apnidukan.salon.api.SalonOfferResponses.NoMessage;
import in.apnidukan.salon.api.SalonOfferResponses.OfferMessageView;
import in.apnidukan.salon.api.SalonOfferResponses.OfferPreview;
import in.apnidukan.salon.api.SalonOfferResponses.OfferState;
import in.apnidukan.salon.api.SalonOfferResponses.OfferView;
import in.apnidukan.salon.api.SalonOfferResponses.OwnerOffer;
import in.apnidukan.salon.api.SalonOfferResponses.PricedService;
import in.apnidukan.salon.api.SalonOfferResponses.TeamOffer;
import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.OfferMessageHours;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.domain.Shift;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.OfferMessageStore;
import in.apnidukan.salon.repo.SalonOfferStore;
import in.apnidukan.salon.repo.SalonOpenDayRepository;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Salon offers on the owner's side: a discount for some days (and hours) that he publishes whenever he likes; the
 * message goes to the salon's past customers between 9:00 and 20:35, at most one a week each (OfferMessageJob).
 * Customers' side (prices, the switches): BookingService.
 */
@Service
public class SalonOfferService {

    /** How far ahead an offer can last: its last day at most this many days after today. */
    static final int MAX_DAYS_AHEAD = 90;

    /** The owner's list shows this many offers: every running or coming one first (so each can be ended), then the
     * newest ended ones. */
    static final int LIST_SIZE = 100;

    /**
     * The message's type: BOOKING_ so the customer app's list shows it (Audience.CUSTOMER), and not SALON_ (those are
     * the salon's own work messages, forgotten when someone leaves it).
     */
    static final String TYPE = "BOOKING_OFFER";

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);
    private static final DateTimeFormatter PAUSE = DateTimeFormatter.ofPattern("d MMM, h:mm a", Locale.ENGLISH)
            .withZone(SalonTime.ZONE);

    private final SalonAccess access;
    private final SalonOfferStore offers;
    private final AppointmentStore appointments;
    private final SalonOpenDayRepository openDays;
    private final SalonSetups setups;
    private final ShopDirectory shops;
    private final Notifications notifications;
    private final OfferPrices prices;
    private final OfferMessageStore messages;
    private final Clock clock;

    public SalonOfferService(SalonAccess access, SalonOfferStore offers, AppointmentStore appointments,
                             SalonOpenDayRepository openDays, SalonSetups setups, ShopDirectory shops,
                             Notifications notifications, OfferPrices prices, OfferMessageStore messages,
                             Clock clock) {
        this.access = access;
        this.offers = offers;
        this.appointments = appointments;
        this.openDays = openDays;
        this.setups = setups;
        this.shops = shops;
        this.notifications = notifications;
        this.prices = prices;
        this.messages = messages;
        this.clock = clock;
    }

    /** The salon's offers, newest first (owner and helpers). */
    @Transactional(readOnly = true)
    public List<OwnerOffer> list(UUID userId) {
        Caller c = access.ownerOrHelper(userId);
        Instant now = clock.instant();
        SalonSetups.Setup setup = setups.of(c.shopId());
        List<BookedService> bookable = setup.bookable();
        return offers.list(c.shopId(), today(now), LIST_SIZE).stream()
                .map(l -> ownerView(l.offer(), l.bookings(), now, setup, bookable, l.message())).toList();
    }

    /**
     * The salon's offers running today or to come, soonest first, for anyone in the salon (a barber too: customers ask
     * him). Without the owner's numbers (messages sent, bookings).
     */
    @Transactional(readOnly = true)
    public List<TeamOffer> current(UUID userId) {
        Caller c = access.caller(userId);
        LocalDate today = today(clock.instant());
        SalonSetups.Setup setup = setups.of(c.shopId());
        List<BookedService> bookable = setup.bookable();
        return offers.current(c.shopId(), today).stream()
                .map(o -> new TeamOffer(OfferView.ofSalon(o, setup.services(), bookable),
                        o.startsOn().isAfter(today) ? OfferState.UPCOMING : OfferState.RUNNING))
                .toList();
    }

    /**
     * What publishing this offer would do: each service's prices, with its lowest in the 30 days before, and whether
     * its message goes, when, and to how many.
     */
    @Transactional(readOnly = true)
    public OfferPreview preview(UUID userId, NewOffer in) {
        Caller c = access.owner(userId);
        Instant now = now();
        Checked checked = check(c, in, now);
        OfferMessageStore.Counts counts = countsAt(c.shopId(), now, checked.pausedUntil());
        MessagePlan plan = plan(checked, counts, now);
        return new OfferPreview(checked.priced(), plan.now() && !plan.afterAnother() ? Few.plain(counts.turn()) : 0,
                checked.offer().percentShown(checked.setup().bookable()), checked.lower().size(), plan);
    }

    /** When a message goes: a pause is over before the offer starts (check), so it waits for that. */
    private static Instant goesAt(Instant now, Instant pausedUntil) {
        return OfferMessageHours.next(pausedUntil == null ? now : pausedUntil);
    }

    /** Who a message would go to on the day it would go if the offer were published now. */
    private OfferMessageStore.Counts countsAt(UUID shopId, Instant now, Instant pausedUntil) {
        return messages.counts(shopId, today(goesAt(now, pausedUntil)));
    }

    /**
     * What happens to this offer's message (OfferMessageJob looks at all of it again when it goes). Whether one goes, and
     * why not, is decided from who visited, never from who takes the salon's offers: "nobody" beside a customer he knows
     * came would tell the owner that this person stopped them.
     */
    private MessagePlan plan(Checked checked, OfferMessageStore.Counts counts, Instant now) {
        UUID shopId = checked.salon().id();
        Instant at = goesAt(now, checked.pausedUntil());
        NoMessage why = checked.lower().isEmpty() ? NoMessage.NOTHING_LOWER
                : !openTimeLeft(shopId, checked.offer(), at) ? NoMessage.OVER_BEFORE
                : counts.visited() == 0 ? NoMessage.NO_CUSTOMERS
                : counts.visited() == counts.alreadyHad() ? NoMessage.ALL_HAD_ONE : null;
        Few had = Few.below5(counts.alreadyHad());
        if (why != null) {
            return new MessagePlan(false, false, null, null, had, false, why);
        }
        // Noted all the same: the week's turns keep anyone from getting both, and if the other is dropped this one goes
        boolean another = messages.waiting(shopId);
        return new MessagePlan(true, at.equals(now), at, another ? null : Few.below5(counts.turn()), had, another, null);
    }

    /**
     * Publishes the offer (owner only), fixes its prices in rupees with each service's lowest price of the 30 days
     * before (OfferPrices), and notes when its message goes to the salon's past customers (plan). Checks, in
     * order: the request's fields (400, before anything is read), the salon is live (409 SALON_NOT_LIVE), the times
     * and dates (400), the salon has services (409 NO_SERVICES) and these are among them (400), the first day inside
     * the booking window (409 OFFER_TOO_FAR), bookings not paused over its start (409 SALON_PAUSED), opening hours
     * set (409 NO_SALON_HOURS), its hours inside the salon's on every open day (409 OFFER_OUTSIDE_HOURS, naming the
     * days), some opening time left in its dates (409 NO_OPEN_TIME), and no running or coming offer on the same
     * services at the same time (409 OFFER_OVERLAPS). A double tap: the second is refused as an overlap, so nobody is
     * told twice.
     */
    @Transactional
    public OwnerOffer publish(UUID userId, NewOffer in) {
        Caller c = access.owner(userId);
        // Read before the locks below: a big salon's read doesn't hold up its day
        OfferMessageStore.Counts counts = countsAt(c.shopId(), clock.instant(), pauseNow(c.shopId()));
        appointments.lockSalonCalendar(c.shopId());   // two offers published at once are checked one after the other
        // Bookings in progress finish first, and those after read the new offer (see ShopDirectory.holdAgainstBookings)
        shops.holdAgainstBookings(c.shopId());
        Instant now = now();
        Checked checked = check(c, in, now);
        MessagePlan plan = plan(checked, counts, now);
        SalonOffer offer = checked.offer().told(plan.goes() ? counts.turn() : 0);
        offers.insert(offer, userId);
        if (plan.goes()) {
            messages.add(offer.id(), c.shopId(), plan.at());   // OfferMessageJob sends it then
        }
        return ownerView(offer, 0, now, checked.setup(), checked.setup().bookable(), plan.goes()
                ? new SalonOfferStore.Message(plan.at(), 0, null, plan.afterAnother()) : null);
    }

    /** When the pause running now ends; null: none. */
    private Instant pauseNow(UUID shopId) {
        SalonSetups.Current current = setups.current(shopId);
        return current.pausedAt(clock.instant()) ? current.pausedUntil() : null;
    }

    /**
     * Online bookings are paused until {@code until} (in SalonDayService's transaction, the pause written already): a
     * message that waited for a longer pause goes when this one ends.
     */
    void pausedUntil(UUID shopId, Instant until) {
        dueBy(shopId, OfferMessageHours.next(until), false);
    }

    /**
     * Online bookings are on again (as above): a message that waited for the end of the pause goes at the next hour
     * messages go; none when the offer is over by then.
     */
    void resumed(UUID shopId) {
        dueBy(shopId, OfferMessageHours.next(now()), true);
    }

    /**
     * The salon's waiting messages go at {@code at} at the latest. Each under its offer's lock, as OfferMessageJob: one
     * that read the old pause has put its message off before we look, one that comes later reads the new one.
     */
    private void dueBy(UUID shopId, Instant at, boolean dropOver) {
        for (UUID offerId : messages.waitingOffers(shopId)) {
            SalonOffer offer = offers.lock(shopId, offerId).orElseThrow();
            Instant due = messages.dueAt(offerId).orElse(null);
            if (due == null) {
                continue;   // it went, or was ended, a moment ago
            }
            Instant next = due.isAfter(at) ? at : due;
            if (dropOver && offer.endsOn().isBefore(today(next))) {
                messages.finish(offerId).ifPresent(told -> offers.setNotified(offerId, told));
            } else if (!next.equals(due)) {
                messages.postpone(offerId, next);
            }
        }
    }

    /**
     * Ends the offer now (owner only): bookings made from now on are at the normal price; those already made keep
     * theirs, and messages about it still waiting aren't sent. 404 if not this salon's; 409 OFFER_OVER if it already
     * ended (early, or its last day is past).
     */
    @Transactional
    public OwnerOffer end(UUID userId, UUID offerId) {
        Caller c = access.owner(userId);
        // A booking in progress (it read the offer) finishes first; one after this reads it ended. The same lock as a
        // pause (ShopDirectory.holdAgainstBookings), taken before the offer's row
        shops.holdAgainstBookings(c.shopId());
        SalonOffer offer = offers.lock(c.shopId(), offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "No such offer."));
        Instant now = clock.instant();
        LocalDate today = today(now);
        if (offer.ended() || offer.endsOn().isBefore(today)) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_OVER", "This offer has already ended.");
        }
        offers.end(offer.id(), now);
        // Not gone (to everybody) yet: it goes no further. Under the offer's lock, as OfferMessageJob
        messages.finish(offer.id()).ifPresent(told -> offers.setNotified(offer.id(), told));
        notifications.cancelPending(offer.id(), TYPE);
        SalonOfferStore.Listed ended = offers.listed(offer.id());
        return ownerView(ended.offer(), ended.bookings(), now, null, setups.of(c.shopId()).bookable(), ended.message());
    }

    // ---------- the checks ----------

    /**
     * An offer that passed every check, with what the preview and the message need.
     * @param offer as publishing saves it, its prices fixed (told to nobody yet)
     * @param lower the services customers can book that are really lower, priced, in the salon's order
     * @param pausedUntil when the pause running now ends; null: none
     */
    record Checked(ShopCard salon, SalonSetups.Setup setup, SalonOffer offer, List<PricedService> priced,
                   List<BookedService> lower, Instant pausedUntil) {
    }

    private Checked check(Caller c, NewOffer in, Instant now) {
        ShopCard salon = shops.find(c.shopId()).filter(s -> "APPROVED".equals(s.status()))
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "SALON_NOT_LIVE",
                        "Offers can be published once your salon is live."));
        if ((in.from() == null) != (in.until() == null)) {
            throw SalonCalendar.invalid(in.from() == null ? "from" : "until", "set both times, or neither");
        }
        Integer fromMin = in.from() == null ? null : SalonTime.minutes("from", in.from());
        Integer toMin = in.until() == null ? null : SalonTime.minutes("until", in.until());
        if (fromMin != null && fromMin >= toMin) {
            throw SalonCalendar.invalid("until", "must be after the start time");
        }
        LocalDate today = today(now);
        if (in.startsOn().isBefore(today)) {
            throw SalonCalendar.invalid("startsOn", "must be today or later");
        }
        if (in.endsOn().isBefore(in.startsOn())) {
            throw SalonCalendar.invalid("endsOn", "must be on or after the first day");
        }
        if (in.endsOn().isAfter(today.plusDays(MAX_DAYS_AHEAD))) {
            throw SalonCalendar.invalid("endsOn", "must be at most " + MAX_DAYS_AHEAD + " days from today");
        }
        // The services: the salon's active ones (as bookings see them), all of them or those picked
        SalonSetups.Current current = setups.current(c.shopId());
        List<BookedService> active = current.setup().services();
        if (active.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_SERVICES", "Add your services before an offer.");
        }
        boolean all = in.serviceIds().isEmpty();
        Set<UUID> picked = new HashSet<>(in.serviceIds());
        Set<UUID> known = active.stream().map(BookedService::serviceId).collect(Collectors.toSet());
        if (!known.containsAll(picked)) {
            throw SalonCalendar.invalid("serviceIds", "must be your salon's services that are switched on");
        }
        List<BookedService> covered = active.stream().filter(s -> all || picked.contains(s.serviceId())).toList();
        // Customers can book only so far ahead: a message about days nobody can book yet would only disappoint
        LocalDate lastBookable = today.plusDays(current.setup().maxDaysAhead());
        if (in.startsOn().isAfter(lastBookable)) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_TOO_FAR", "Customers can book up to "
                    + current.setup().maxDaysAhead() + " days ahead, so start the offer by "
                    + DAY.format(lastBookable) + ".", Map.of("lastStart", lastBookable.toString()));
        }
        Instant firstMoment = Availability.dayStart(in.startsOn()).plusSeconds(60L * (fromMin == null ? 0 : fromMin));
        if (current.pausedAt(now) && current.pausedUntil().isAfter(firstMoment)) {
            throw new ApiException(HttpStatus.CONFLICT, "SALON_PAUSED", "Online bookings are paused until "
                    + PAUSE.format(current.pausedUntil()) + ". Resume them first, or start the offer after that.");
        }
        requireInsideHours(c.shopId(), in.startsOn(), in.endsOn(), fromMin, toMin, now);
        for (SalonOffer other : offers.current(c.shopId(), in.startsOn())) {
            // An offer whose services are all switched off since covers nothing any more: not in the way
            // (nor of a service added after it was published: that one isn't in it)
            Set<UUID> stillOn = known.stream().filter(other::covers).collect(Collectors.toSet());
            if (!stillOn.isEmpty() && other.overlaps(in.startsOn(), in.endsOn(), fromMin, toMin, all, picked)
                    && (all || picked.stream().anyMatch(stillOn::contains))) {
                throw new ApiException(HttpStatus.CONFLICT, "OFFER_OVERLAPS", "It overlaps your " + other.percentOff()
                        + "% offer (" + when(other) + ") on the same services. Pick other days, hours or services, "
                        + "or end that offer first.", Map.of("offerId", other.id()));
            }
        }
        List<OfferPrices.Fixed> fixed = prices.fix(c.shopId(), covered.stream().map(s -> new OfferPrices.Item(
                s.serviceId(), s.name(), s.pricePaise(), s.priceIsFrom())).toList(), in.percentOff(), now);
        SalonOffer offer = new SalonOffer(UUID.randomUUID(), c.shopId(), in.percentOff(), all, all ? Set.of() : picked,
                in.startsOn(), in.endsOn(), fromMin, toMin, null, 0, now,
                OfferPrices.byService(fixed.stream().map(OfferPrices.Fixed::price).toList()), now);
        // One nobody here does isn't on the salon's page: the message never sends people looking for it
        Set<UUID> bookable = current.setup().bookable().stream().map(BookedService::serviceId)
                .collect(Collectors.toSet());
        List<PricedService> priced = new ArrayList<>();
        List<BookedService> lower = new ArrayList<>();
        for (int i = 0; i < covered.size(); i++) {
            BookedService line = offer.line(covered.get(i));
            boolean canBook = bookable.contains(line.serviceId());
            priced.add(PricedService.of(line, fixed.get(i).lastOn(), canBook));
            if (canBook && line.reallyLower()) {
                lower.add(line);
            }
        }
        return new Checked(salon, current.setup(), offer, priced, lower,
                current.pausedAt(now) ? current.pausedUntil() : null);
    }

    /**
     * The offer's hours must lie inside the salon's opening hours on every day it is open in the offer's dates
     * (weekly offs and closed days are skipped: nobody books then), and some of that time must still be ahead.
     */
    private void requireInsideHours(UUID shopId, LocalDate starts, LocalDate ends, Integer fromMin, Integer toMin,
                                    Instant now) {
        Map<Integer, Shift> week = new LinkedHashMap<>();
        openDays.findByShopIdOrderByWeekdayAsc(shopId).forEach(d -> week.put(d.day().weekday(), d.day()));
        if (week.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_SALON_HOURS", "Set your opening hours first.");
        }
        Set<LocalDate> closed = appointments.closures(shopId, Availability.dayStart(starts)).stream()
                .map(cl -> LocalDate.ofInstant(cl.startsAt(), SalonTime.ZONE))
                .collect(Collectors.toSet());
        LocalDate today = today(now);
        int minuteNow = LocalTime.ofInstant(now, SalonTime.ZONE).toSecondOfDay() / 60;
        Map<Integer, Shift> outside = new LinkedHashMap<>();
        boolean timeLeft = false;
        for (LocalDate d = starts; !d.isAfter(ends); d = d.plusDays(1)) {
            Shift open = week.get(d.getDayOfWeek().getValue());
            if (open == null || closed.contains(d)) {
                continue;
            }
            if (fromMin != null && (fromMin < open.startMin() || toMin > open.endMin())) {
                outside.putIfAbsent(open.weekday(), open);
                continue;
            }
            int endsAt = toMin != null ? toMin : open.endMin();
            timeLeft |= d.isAfter(today) || endsAt > minuteNow;
        }
        if (!outside.isEmpty()) {
            List<Map<String, Object>> days = new ArrayList<>();
            List<String> said = new ArrayList<>();
            for (Shift s : outside.values()) {
                String name = DayOfWeek.of(s.weekday()).getDisplayName(TextStyle.FULL, Locale.ENGLISH);
                said.add(name + " " + SalonTime.format(s.startMin()) + "–" + SalonTime.format(s.endMin()));
                days.add(Map.of("weekday", s.weekday(), "open", SalonTime.format(s.startMin()),
                        "close", SalonTime.format(s.endMin())));
            }
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_OUTSIDE_HOURS", "The offer's hours must be inside "
                    + "your opening hours: " + String.join(", ", said) + ".", Map.of("days", days));
        }
        if (!timeLeft) {   // openTimeLeft at this moment
            throw new ApiException(HttpStatus.CONFLICT, "NO_OPEN_TIME",
                    "Your salon isn't open at any time left in these dates.");
        }
    }

    /** Whether the salon has opening time inside this offer's days and hours after {@code at}. */
    private boolean openTimeLeft(UUID shopId, SalonOffer offer, Instant at) {
        Map<Integer, Shift> week = new HashMap<>();
        openDays.findByShopIdOrderByWeekdayAsc(shopId).forEach(d -> week.put(d.day().weekday(), d.day()));
        Set<LocalDate> closed = appointments.closures(shopId, Availability.dayStart(offer.startsOn())).stream()
                .map(cl -> LocalDate.ofInstant(cl.startsAt(), SalonTime.ZONE)).collect(Collectors.toSet());
        LocalDate day = today(at);
        int minute = LocalTime.ofInstant(at, SalonTime.ZONE).toSecondOfDay() / 60;
        for (LocalDate d = offer.startsOn().isAfter(day) ? offer.startsOn() : day; !d.isAfter(offer.endsOn());
             d = d.plusDays(1)) {
            Shift open = week.get(d.getDayOfWeek().getValue());
            if (open != null && !closed.contains(d) && (d.isAfter(day)
                    || (offer.toMin() == null ? open.endMin() : offer.toMin()) > minute)) {
                return true;
            }
        }
        return false;
    }

    // ---------- views and texts ----------

    /** @param setup not needed for an ended offer */
    private static OwnerOffer ownerView(SalonOffer o, int bookings, Instant now, SalonSetups.Setup setup,
                                        List<BookedService> bookable, SalonOfferStore.Message message) {
        LocalDate today = today(now);
        OfferState state = o.ended() || o.endsOn().isBefore(today) ? OfferState.ENDED
                : o.startsOn().isAfter(today) ? OfferState.UPCOMING : OfferState.RUNNING;
        OfferView view = state == OfferState.ENDED ? OfferView.ended(o, bookable)
                : OfferView.ofSalon(o, setup.services(), bookable);
        OfferMessageView shown = messageView(o, message);
        // What an older app prints as "Sent to N": not before it goes
        boolean going = shown.state() == MessageState.SENT || shown.state() == MessageState.WAITING
                && !shown.afterAnother() && !shown.at().isAfter(now);
        return new OwnerOffer(view, state, o.createdAt(), o.endedAt(), going ? Few.plain(people(o, message)) : 0,
                bookings, shown);
    }

    /** How many got it so far; before the first: how many are expected. */
    private static int people(SalonOffer o, SalonOfferStore.Message m) {
        return m == null || m.sentAt() == null ? o.notified() : m.told();
    }

    /**
     * An offer's message as noted; one from before V283 went when it was published. One waiting for a pause that ends
     * after the offer does: none, unless he resumes before.
     */
    static OfferMessageView messageView(SalonOffer o, SalonOfferStore.Message m) {
        if (m == null) {
            return o.notified() == 0 ? OfferMessageView.NONE
                    : new OfferMessageView(MessageState.SENT, o.createdAt(), Few.below5(o.notified()), false);
        }
        if (m.sentAt() != null) {
            return new OfferMessageView(MessageState.SENT, m.sentAt(), Few.below5(m.told()), false);
        }
        return m.dueAt() == null || o.endsOn().isBefore(today(m.dueAt())) ? OfferMessageView.NONE
                : new OfferMessageView(MessageState.WAITING, m.dueAt(),
                        m.afterAnother() ? null : Few.below5(o.notified()), m.afterAnother());
    }

    /** "12 Nov – 16 Nov, 12:00–16:00", "12 Nov" for one day; the hours only when set. */
    static String when(SalonOffer o) {
        String days = o.startsOn().equals(o.endsOn()) ? DAY.format(o.startsOn())
                : DAY.format(o.startsOn()) + " – " + DAY.format(o.endsOn());
        return o.fromMin() == null ? days
                : days + ", " + SalonTime.format(o.fromMin()) + "–" + SalonTime.format(o.toMin());
    }

    /** Cut to microseconds, what the database stores: the list gives the same moment as publishing did. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static LocalDate today(Instant now) {
        return LocalDate.ofInstant(now, SalonTime.ZONE);
    }
}

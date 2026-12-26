package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.CantFindViews.CantFindCard;
import in.apnidukan.salon.api.CantFindViews.CardState;
import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.domain.AppointmentStatus;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.CantFindMessage;
import in.apnidukan.salon.domain.CantFindMessage.Answer;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.CantFindStore;
import in.apnidukan.salon.repo.CantFindStore.Open;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * "I can't find the salon": one ready message about a booking, from 30 minutes before it until the kept time ends, answered in one tap.
 * What the numbers mean is {@link CantFindMessage}'s; who may do what is BookingService's (the customer) and SalonDayService's.
 *
 * <p>Whoever changes something here holds the booking's row and took the time after that, so of two at once the second sees what the
 * first did: two answers (the first counts), an answer and a cancel, an answer and the end of the kept time. The message "nobody
 * answered" waits in the queue from the moment it is sent and is taken back by an answer; no job looks for it.
 */
@Component
class CantFind {

    private final CantFindStore store;
    private final AppointmentStore appointments;
    private final SalonNotices notices;
    private final ShopDirectory shops;
    private final UserDirectory users;

    CantFind(CantFindStore store, AppointmentStore appointments, SalonNotices notices, ShopDirectory shops, UserDirectory users) {
        this.store = store;
        this.appointments = appointments;
        this.notices = notices;
        this.shops = shops;
        this.users = users;
    }

    /**
     * What was sent for a booking.
     * @param atThisTime for the time it has now; null: nothing
     * @param movedFrom  for the time from which it was moved although it was too late for that; null: it wasn't
     */
    record Sent(CantFindMessage atThisTime, CantFindMessage movedFrom) {
        static final Sent NOTHING = new Sent(null, null);

        /** Cancelled now it wouldn't count as late, because the salon didn't answer: the customer's one in 90 days. */
        boolean cancelWontCount(Instant now) {
            return letOff(now).isPresent();
        }

        /** When it was moved from an earlier time although it was too late for that; null: it wasn't. */
        Instant movedAt() {
            return movedFrom == null ? null : movedFrom.movedAt();
        }

        private Optional<CantFindMessage> letOff(Instant now) {
            return Optional.ofNullable(atThisTime).filter(m -> m.cancelWontCount(now))
                    .or(() -> Optional.ofNullable(movedFrom).filter(CantFindMessage::cancelAfterMoveWontCount));
        }
    }

    /** One read for all: for a customer's screens and what they do. {@link Sent#NOTHING} for the others. */
    Map<UUID, Sent> sent(Collection<Appointment> bookings, Instant now) {
        // One cancelled long before its time too: moved there from a time that was too late, the cancel counted
        return sentEver(bookings.stream().filter(a -> a.isBooking() && a.startsAt().isAfter(now.minus(CantFindMessage.FREE_AGAIN))
                && (a.status() == AppointmentStatus.CONFIRMED || a.status() == AppointmentStatus.CANCELLED_BY_CUSTOMER
                || !now.isBefore(a.startsAt().minus(CantFindMessage.FROM)))).toList());
    }

    /** The same for our team, whenever they are. */
    Map<UUID, Sent> sentEver(Collection<Appointment> bookings) {
        Map<UUID, Instant> starts = bookings.stream().filter(Appointment::isBooking)
                .collect(Collectors.toMap(Appointment::id, Appointment::startsAt, (one, same) -> one));
        if (starts.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Sent> out = new HashMap<>();
        for (CantFindMessage m : store.of(starts.keySet())) {
            Sent s = out.getOrDefault(m.appointmentId(), Sent.NOTHING);
            boolean thisTime = m.startsAt().equals(starts.get(m.appointmentId()));
            out.put(m.appointmentId(), new Sent(thisTime ? m : s.atThisTime(), m.movedAt() != null ? m : s.movedFrom()));
        }
        return out;
    }

    Sent sent(Appointment a, Instant now) {
        return sent(List.of(a), now).getOrDefault(a.id(), Sent.NOTHING);
    }

    /** What was sent for the times these bookings have; nothing is read for one it is too early for. */
    Map<UUID, CantFindMessage> of(Collection<Appointment> bookings, Instant now) {
        Map<UUID, Instant> starts = bookings.stream().filter(a -> a.isBooking() && !now.isBefore(a.startsAt().minus(CantFindMessage.FROM))
                        && a.startsAt().isAfter(now.minus(CantFindMessage.FREE_AGAIN)))
                .collect(Collectors.toMap(Appointment::id, Appointment::startsAt, (one, same) -> one));
        return starts.isEmpty() ? Map.of() : store.of(starts.keySet()).stream()
                .filter(m -> m.startsAt().equals(starts.get(m.appointmentId())))
                .collect(Collectors.toMap(CantFindMessage::appointmentId, m -> m));
    }

    private Optional<CantFindMessage> of(Appointment a, Instant now) {
        return Optional.ofNullable(of(List.of(a), now).get(a.id()));
    }

    // ---------- the customer ----------

    /** Again within the 3 minutes, answered, or a third time: nothing happens. */
    void send(Appointment a, Instant now) {
        requireOpen(a, now);
        Instant from = a.startsAt().minus(CantFindMessage.FROM);
        if (now.isBefore(from)) {
            throw SalonDayService.wrongStatus("You can send this from 30 minutes before your booking.",
                    Map.of("reason", "TOO_EARLY", "sendFrom", from.toString()));
        }
        CantFindMessage before = of(a, now).orElse(null);
        if (before != null && !before.canSendAgain(now)) {
            return;
        }
        if (before == null) {
            store.send(a, now);
        } else {
            store.again(before, now);
        }
        appointments.touch(a.id());
        Instant noAnswerAt = now.plus(CantFindMessage.ANSWER_WITHIN);
        notices.cantFind(a, appointments.services(List.of(a.id())).getOrDefault(a.id(), List.of()), shops.find(a.shopId()).orElseThrow(), now,
                noAnswerAt.isBefore(a.startsAt().plus(CantFindMessage.KEPT)) ? noAnswerAt : null);
    }

    private static void requireOpen(Appointment a, Instant now) {
        if (a.status() != AppointmentStatus.CONFIRMED) {
            throw SalonDayService.changed();
        }
        Instant until = a.startsAt().plus(CantFindMessage.KEPT);
        if (!now.isBefore(until)) {
            throw SalonDayService.wrongStatus("The time was kept until " + SalonDayService.clockTime(until) + ".",
                    Map.of("reason", "HELD_OVER", "heldUntil", until.toString()));
        }
    }

    boolean mayMoveLater(Appointment a, Instant now) {
        return a.status() == AppointmentStatus.CONFIRMED && of(a, now).filter(m -> m.canMoveLater(now)).isPresent();
    }

    /** @param before the booking as it was */
    void movedLater(Appointment before, Instant now) {
        of(before, now).ifPresent(m -> store.movedLater(m, now));
    }

    /** A late cancel that doesn't count, and is the customer's one in 90 days from now on. */
    boolean letOffCancel(Sent sent, Instant now) {
        return sent.letOff(now).filter(store::letOff).isPresent();
    }

    // ---------- missed ----------

    /** Of these missed bookings, those that don't count. In the customers' order, so two rounds at once never wait for each other. */
    Set<UUID> letOff(Collection<Appointment> missed, Instant now) {
        return of(missed, now).values().stream().filter(CantFindMessage::wontCount)
                .sorted(java.util.Comparator.comparing(CantFindMessage::customerId).thenComparing(CantFindMessage::startsAt))
                .filter(store::letOff).map(CantFindMessage::appointmentId).collect(Collectors.toSet());
    }

    void giveBack(Appointment a) {
        store.giveBack(a.customerId(), a.id());
    }

    // ---------- the salon ----------

    void seen(Appointment a, Instant now) {
        if (a.status() == AppointmentStatus.CONFIRMED && now.isBefore(a.startsAt().plus(CantFindMessage.KEPT))) {
            of(a, now).filter(m -> m.seenAt() == null).ifPresent(m -> store.seen(m, now));
        }
    }

    CantFindCard answer(Caller c, Appointment a, Answer answer, Instant now) {
        CantFindMessage m = of(a, now).orElse(null);
        if (m != null && m.answer() != null) {
            if (m.answer() != answer || !c.userId().equals(m.answeredBy())) {
                throw alreadyAnswered(m);
            }
            return card(c, new Open(m, a.staffId(), a.status(), a.givenOnSalonsWord()), now);   // a double tap
        }
        requireOpen(a, now);
        if (m == null) {
            throw SalonDayService.wrongStatus("Nothing was sent for this time.", Map.of("reason", "NOT_ASKED"));
        }
        store.answer(m, answer, c.userId(), now);
        appointments.touch(a.id());
        notices.cantFindAnswered(a, shops.find(a.shopId()).orElseThrow(), answer, now);
        return card(c, new Open(of(a, now).orElseThrow(), a.staffId(), a.status(), a.givenOnSalonsWord()), now);
    }

    private ApiException alreadyAnswered(CantFindMessage m) {
        Map<String, Object> details = new HashMap<>();
        details.put("answer", m.answer().name());
        Person by = m.answeredBy() == null ? null : users.find(List.of(m.answeredBy())).get(m.answeredBy());
        if (by != null && by.name() != null) {
            details.put("answeredBy", by.name());
        }
        return new ApiException(HttpStatus.CONFLICT, "ALREADY_ANSWERED", "Somebody else has answered.", details);
    }

    /** @param changesAt when they are no longer right by themselves; null: they stay as they are */
    record Cards(List<CantFindCard> cards, Instant changesAt) {
        static final Cards NONE = new Cards(List.of(), null);
    }

    /** What this caller sees on a day that began then: a barber his own. Three reads, whatever their number; one when there are none. */
    Cards cards(Caller c, Instant dayStart, Instant now) {
        List<Open> open = store.open(c.shopId(), dayStart.minus(CantFindMessage.KEPT)).stream().filter(o -> c.actsFor(o.staffId()))
                .filter(o -> o.message().answer() == null || waiting(o, now)).toList();
        return open.isEmpty() ? Cards.NONE : new Cards(cards(c, open, now), open.stream().filter(o -> waiting(o, now))
                .map(o -> o.message().keptUntil()).min(Instant::compareTo).orElse(null));
    }

    private static boolean waiting(Open o, Instant now) {
        return o.status() == AppointmentStatus.CONFIRMED && now.isBefore(o.message().keptUntil());
    }

    private CantFindCard card(Caller c, Open o, Instant now) {
        return cards(c, List.of(o), now).get(0);
    }

    private List<CantFindCard> cards(Caller c, List<Open> open, Instant now) {
        Map<UUID, List<BookedService>> services = appointments.services(open.stream().map(o -> o.message().appointmentId()).toList());
        Map<UUID, Person> people = users.find(open.stream().flatMap(o -> Stream.of(o.message().customerId(), o.message().answeredBy()))
                .filter(Objects::nonNull).collect(Collectors.toCollection(HashSet::new)));
        return open.stream().map(o -> {
            CantFindMessage m = o.message();
            Person customer = people.get(m.customerId());
            Person by = m.answeredBy() == null ? null : people.get(m.answeredBy());
            CardState state = m.answer() == Answer.COMING_OUT ? CardState.COMING_OUT : m.answer() == Answer.WILL_CALL ? CardState.WILL_CALL
                    : waiting(o, now) ? CardState.WAITING : CardState.NOBODY_ANSWERED;
            return new CantFindCard(m.appointmentId(), customer == null || customer.name() == null ? "Customer" : customer.name(),
                    c.ownerOrHelper() && customer != null ? customer.phone() : null,
                    services.getOrDefault(m.appointmentId(), List.of()).stream().map(BookedService::name).toList(), m.startsAt(), m.keptUntil(),
                    m.lastSentAt(), state, by == null ? null : by.name(), c.userId().equals(m.answeredBy()), c.ownerOrHelper(),
                    !m.wontCount() && !o.onSalonsWord());
        }).toList();
    }

    /** How long what was sent and answered is kept. */
    static final Duration KEEP = CantFindMessage.FREE_AGAIN;
}

package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.SupportVisits;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.domain.AppointmentStatus;
import in.apnidukan.salon.domain.CancelReasonCode;
import in.apnidukan.salon.domain.CantFindMessage;
import in.apnidukan.salon.domain.SalonStaff;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.SalonStaffRepository;
import in.apnidukan.salon.repo.StrikeStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@link SupportVisits}: the bookings, with their salons' and barbers' names; and a walk-in visit for the one account
 * asked to rate it (walk_in_follow_ups.prompt_to, as GET /bookings/{id}), which has no booking number.
 */
@Service
public class SalonSupportVisits implements SupportVisits {

    private final AppointmentStore appointments;
    private final SalonStaffRepository staff;
    private final ShopDirectory shops;
    private final CantFind messages;
    private final StrikeStore strikes;
    private final UserDirectory users;
    private final Clock clock;
    private final in.apnidukan.salon.repo.VisitFollowUpStore followUps;

    public SalonSupportVisits(AppointmentStore appointments, SalonStaffRepository staff, ShopDirectory shops,
                              in.apnidukan.salon.repo.VisitFollowUpStore followUps, CantFind messages, StrikeStore strikes,
                              UserDirectory users, Clock clock) {
        this.messages = messages;
        this.strikes = strikes;
        this.users = users;
        this.clock = clock;
        this.followUps = followUps;
        this.appointments = appointments;
        this.staff = staff;
        this.shops = shops;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Visit> ofCustomer(UUID customerId, UUID bookingId) {
        return appointments.find(bookingId).filter(a -> a.isBooking() ? customerId.equals(a.customerId())
                        : followUps.walkInRater(a.id()).filter(customerId::equals).isPresent())
                .map(a -> visit(a, shops.find(a.shopId()).orElse(null),
                        staff.findById(a.staffId()).map(SalonStaff::getName).orElse(null),
                        cancelCodes(List.of(a)).get(a.id())));
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Visit> find(Collection<UUID> bookingIds) {
        List<Appointment> found = appointments.findAll(bookingIds);
        Map<UUID, ShopCard> salons = shops.findAll(found.stream().map(Appointment::shopId)
                .collect(Collectors.toSet()));
        Map<UUID, String> barbers = new HashMap<>();
        staff.findAllById(found.stream().map(Appointment::staffId).collect(Collectors.toSet()))
                .forEach(b -> barbers.put(b.getId(), b.getName()));
        Map<UUID, CancelReasonCode> codes = cancelCodes(found);
        Map<UUID, Visit> out = new HashMap<>();
        found.forEach(a -> out.put(a.id(), visit(a, salons.get(a.shopId()), barbers.get(a.staffId()),
                codes.get(a.id()))));
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Visit> findForTeam(Collection<UUID> bookingIds) {
        Map<UUID, Visit> found = find(bookingIds);
        Map<UUID, String> phones = found.isEmpty() ? Map.of() : shops.ownerPhones(found.values().stream()
                .map(Visit::salonId).collect(Collectors.toSet()));
        Map<UUID, NotFound> lost = found.isEmpty() ? Map.of() : lost(appointments.findAll(found.keySet()));
        Map<UUID, Visit> out = new HashMap<>();
        found.forEach((id, v) -> out.put(id, new Visit(v.bookingId(), v.bookingNo(), v.salonId(), v.salonName(),
                v.startsAt(), v.status(), v.barberName(), v.bookedAt(), v.startedAt(), v.finishedAt(),
                phones.get(v.salonId()), v.cancelReasonCode(), lost.get(id))));
        return out;
    }

    /**
     * For bookings for which it could be sent (from 30 minutes before the visit on), or was, for the time they have now or, moved since, for
     * the one before: a new time may be days ahead.
     */
    private Map<UUID, NotFound> lost(List<Appointment> list) {
        Instant now = clock.instant();
        List<Appointment> bookings = list.stream().filter(Appointment::isBooking).toList();
        if (bookings.isEmpty()) {
            return Map.of();
        }
        Map<UUID, CantFind.Sent> all = messages.sentEver(bookings);
        Map<UUID, CantFindMessage> sent = new HashMap<>();
        all.forEach((id, s) -> sent.put(id, s.atThisTime() != null ? s.atThisTime() : s.movedFrom()));
        sent.values().removeIf(Objects::isNull);
        List<Appointment> could = bookings.stream().filter(a -> sent.containsKey(a.id()) || !now.isBefore(a.startsAt().minus(CantFindMessage.FROM)))
                .toList();
        if (could.isEmpty()) {
            return Map.of();
        }
        Set<UUID> counted = strikes.struck(could.stream().map(Appointment::id).toList());
        Set<UUID> who = sent.values().stream().map(CantFindMessage::answeredBy).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, UserDirectory.Person> people = who.isEmpty() ? Map.of() : users.find(who);
        Map<UUID, NotFound> out = new HashMap<>();
        for (Appointment a : could) {
            CantFindMessage m = sent.get(a.id());
            boolean strike = counted.contains(a.id());
            UserDirectory.Person by = m == null || m.answeredBy() == null ? null : people.get(m.answeredBy());
            out.put(a.id(), m == null ? new NotFound(null, null, null, null, null, false, strike, null, null)
                    : new NotFound(m.sentAt(), m.seenAt(), m.answer() == null ? null : m.answer().name(), m.answeredAt(),
                            by == null ? null : by.name(), m.noAnswer(now), strike, m.startsAt(), all.get(a.id()).movedAt()));
        }
        return out;
    }

    private Map<UUID, CancelReasonCode> cancelCodes(List<Appointment> list) {
        return appointments.cancelCodes(list, SalonDayService.NO_SHOW_UNDONE);
    }

    private static Visit visit(Appointment a, ShopCard salon, String barber, CancelReasonCode code) {
        return new Visit(a.id(), a.bookingNo(), a.shopId(), salon == null ? null : salon.name(), a.startsAt(),
                a.status().name(), barber, a.createdAt(), a.startedAt(),
                a.status() == AppointmentStatus.COMPLETED ? a.endsAt() : null, null,
                code == null ? null : code.name(), null);
    }
}

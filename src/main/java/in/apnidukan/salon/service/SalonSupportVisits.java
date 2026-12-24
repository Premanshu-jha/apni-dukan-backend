package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.SupportVisits;
import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.domain.AppointmentStatus;
import in.apnidukan.salon.domain.CancelReasonCode;
import in.apnidukan.salon.domain.SalonStaff;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.SalonStaffRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    private final in.apnidukan.salon.repo.VisitFollowUpStore followUps;

    public SalonSupportVisits(AppointmentStore appointments, SalonStaffRepository staff, ShopDirectory shops,
                              in.apnidukan.salon.repo.VisitFollowUpStore followUps) {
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
        Map<UUID, Visit> out = new HashMap<>();
        found.forEach((id, v) -> out.put(id, new Visit(v.bookingId(), v.bookingNo(), v.salonId(), v.salonName(),
                v.startsAt(), v.status(), v.barberName(), v.bookedAt(), v.startedAt(), v.finishedAt(),
                phones.get(v.salonId()), v.cancelReasonCode())));
        return out;
    }

    private Map<UUID, CancelReasonCode> cancelCodes(List<Appointment> list) {
        return appointments.cancelCodes(list, SalonDayService.NO_SHOW_UNDONE);
    }

    private static Visit visit(Appointment a, ShopCard salon, String barber, CancelReasonCode code) {
        return new Visit(a.id(), a.bookingNo(), a.shopId(), salon == null ? null : salon.name(), a.startsAt(),
                a.status().name(), barber, a.createdAt(), a.startedAt(),
                a.status() == AppointmentStatus.COMPLETED ? a.endsAt() : null, null,
                code == null ? null : code.name());
    }
}

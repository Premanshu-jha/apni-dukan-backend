package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.SupportVisits;
import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.repo.AppointmentStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** {@link SupportVisits}: the bookings, with their salons' names. */
@Service
public class SalonSupportVisits implements SupportVisits {

    private final AppointmentStore appointments;
    private final ShopDirectory shops;

    public SalonSupportVisits(AppointmentStore appointments, ShopDirectory shops) {
        this.appointments = appointments;
        this.shops = shops;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Visit> ofCustomer(UUID customerId, UUID bookingId) {
        return appointments.find(bookingId).filter(a -> a.isBooking() && customerId.equals(a.customerId()))
                .map(a -> visit(a, shops.find(a.shopId()).orElse(null)));
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Visit> find(Collection<UUID> bookingIds) {
        List<Appointment> found = appointments.findAll(bookingIds);
        Map<UUID, ShopCard> salons = shops.findAll(found.stream().map(Appointment::shopId)
                .collect(Collectors.toSet()));
        Map<UUID, Visit> out = new HashMap<>();
        found.forEach(a -> out.put(a.id(), visit(a, salons.get(a.shopId()))));
        return out;
    }

    private static Visit visit(Appointment a, ShopCard salon) {
        return new Visit(a.id(), a.bookingNo(), a.shopId(), salon == null ? null : salon.name(), a.startsAt());
    }
}

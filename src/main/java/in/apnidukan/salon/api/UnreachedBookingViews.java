package in.apnidukan.salon.api;

import in.apnidukan.salon.repo.BookingAlertStore.Why;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Bookings that reached no phone of their salon, for our team to call. */
public final class UnreachedBookingViews {

    private UnreachedBookingViews() {
    }

    /**
     * @param more       there are others, later ones
     * @param notSending many salons within an hour: our side; else null
     */
    public record UnreachedBookings(List<Unreached> bookings, boolean more, NotSending notSending) {
        public UnreachedBookings {
            bookings = List.copyOf(bookings);
        }
    }

    public record NotSending(int salons, int bookings) {
    }

    /**
     * @param publicNumber the one customers see; may be null
     * @param ownerNumber  the one the owner signs in with
     * @param customerName the customer's first name; null: none given
     * @param moved        the salon knew of it, but not of this time
     * @param since        when we found out
     */
    public record Unreached(UUID bookingId, UUID salonId, long shopCode, String salonName, String area, String city, String publicNumber,
                            String ownerName, String ownerNumber, String bookingNo, Instant startsAt, List<String> services, String barber, String customerName,
                            Instant bookedAt, boolean moved, Why why, Instant since) {
        public Unreached {
            services = List.copyOf(services);
        }
    }

    /** @param name her first name; null: none given */
    public record CustomerNumber(String name, String phone) {
    }

    public record Called(@NotEmpty @Size(max = 50) List<@NotNull UUID> bookingIds) {
        public Called {
            bookingIds = bookingIds == null ? null : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(bookingIds));
        }
    }
}

package in.apnidukan.salon.api;

import in.apnidukan.salon.domain.SalonServiceItem;
import in.apnidukan.salon.domain.SalonSettings;
import in.apnidukan.salon.domain.SalonStaff;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.domain.ServiceDetails;
import in.apnidukan.salon.domain.Shift;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** What the salon setup endpoints return. Each carries a version to send back with the next edit. */
public final class SalonResponses {

    private SalonResponses() {
    }

    /**
     * A service as the salon sets it up.
     * @param returnAfterDays days after a visit the customer is reminded to come back for it; 0 = no reminder
     * @param priceUnderHalf only in the answer to an edit: the new price is under half the old one
     */
    public record ServiceResponse(UUID id, String name, int durationMinutes, long pricePaise, boolean priceIsFrom,
                                  boolean active, int sortOrder, int returnAfterDays, long version, Instant createdAt,
                                  Instant updatedAt, String icon, boolean priceUnderHalf, int photosTakenOff) {

        public static ServiceResponse from(SalonServiceItem item) {
            return from(item, false);
        }

        public static ServiceResponse from(SalonServiceItem item, boolean priceUnderHalf) {
            return from(item, priceUnderHalf, 0);
        }

        /** @param photosTakenOff it is a service for children since this save: so many photos of it left the page */
        public static ServiceResponse from(SalonServiceItem item, boolean priceUnderHalf, int photosTakenOff) {
            ServiceDetails d = item.details();
            return new ServiceResponse(item.getId(), d.name(), d.durationMin(), d.pricePaise(), d.priceIsFrom(),
                    d.active(), d.sortOrder(), d.returnAfterDays(), item.getVersion(), item.getCreatedAt(),
                    item.getUpdatedAt(), d.icon() == null ? null : d.icon().name(), priceUnderHalf, photosTakenOff);
        }
    }

    /**
     * A barber with the services he does and his week.
     * @param hours sorted by day, then start time
     * @param loginPhone the phone of his own sign-in, or null if he has none
     * @param photoFileId his photo (open it with GET /files/{id}/link), or null
     * @param invitedPhone the phone invited to sign in as him, while that invitation waits (owner only), else null
     * @param bestAt the services customers see as "Best at" (at most 3, each one of serviceIds)
     * @param woman  the owner told customers she is a woman, with her yes ("Your salon's page"); false says nothing
     * @param womanTickEnded this save gave the profile another name, so that tick is gone: the owner asks again
     * @param askSamePerson before another name is saved, ask whether it is still the same person (UpdateStaff.samePerson): customers see her as a
     *               woman, somebody with a coming booking asked for this one by name, or somebody can open the salon through this
     *               profile (a sign-in or a waiting invitation; not the owner's own)
     */
    public record StaffResponse(UUID id, String name, boolean active, List<UUID> serviceIds, List<ShiftOut> hours,
                                String loginPhone, UUID photoFileId, long version, Instant createdAt,
                                Instant updatedAt, String invitedPhone, List<UUID> bestAt, boolean woman, boolean womanTickEnded,
                                boolean askSamePerson) {

        public StaffResponse {
            bestAt = List.copyOf(bestAt);
        }

        public StaffResponse womanTickEnds() {
            return new StaffResponse(id, name, active, serviceIds, hours, loginPhone, photoFileId, version, createdAt, updatedAt, invitedPhone, bestAt,
                    woman, true, askSamePerson);
        }

        public static StaffResponse from(SalonStaff staff, List<UUID> serviceIds, List<Shift> shifts,
                                         String loginPhone, String invitedPhone, List<UUID> bestAt, boolean woman,
                                         boolean askSamePerson) {
            List<ShiftOut> hours = shifts.stream()
                    .sorted(Comparator.comparingInt(Shift::weekday).thenComparingInt(Shift::startMin))
                    .map(ShiftOut::from)
                    .toList();
            return new StaffResponse(staff.getId(), staff.getName(), staff.isActive(), serviceIds, hours, loginPhone,
                    staff.getPhotoFileId(), staff.getVersion(), staff.getCreatedAt(), staff.getUpdatedAt(),
                    invitedPhone, bestAt, woman, false, askSamePerson);
        }
    }

    /** A block of working hours, times as "HH:mm" in salon time. */
    public record ShiftOut(int weekday, String start, String end) {

        static ShiftOut from(Shift shift) {
            return new ShiftOut(shift.weekday(), SalonTime.format(shift.startMin()), SalonTime.format(shift.endMin()));
        }
    }

    /**
     * The salon's opening hours.
     * @param version send it back with PUT /salon/hours; null while none are set
     * @param days    the open days, Monday first; a weekday missing is closed. Empty while none are set
     */
    public record HoursResponse(String version, List<BookingResponses.DayHours> days) {

        public HoursResponse {
            days = List.copyOf(days);
        }
    }

    /**
     * A barber whose hours fall outside the salon's new hours (409 STAFF_HOURS_OUTSIDE lists them).
     */
    public record StaffOutside(UUID staffId, String name) {
    }

    /**
     * A common service the owner can tick at registration, with a suggested time and come-back interval; the owner
     * sets the price (and may change the rest).
     * @param priceIsFrom suggested: the price can go up at the salon ("from ₹..."), as CreateService.priceIsFrom
     */
    public record CatalogService(String name, int durationMinutes, int returnAfterDays, boolean priceIsFrom) {
    }

    /**
     * The salon's booking settings.
     * @param version   null while the defaults are in use (nothing saved yet)
     * @param updatedAt null while the defaults are in use
     */
    public record SettingsResponse(int minLeadMinutes, int maxDaysAhead, Long version, Instant updatedAt) {

        public static SettingsResponse from(SalonSettings settings) {
            return new SettingsResponse(settings.getMinLeadMin(), settings.getMaxDaysAhead(), settings.getVersion(),
                    settings.getVersion() == null ? null : settings.getUpdatedAt());
        }
    }
}

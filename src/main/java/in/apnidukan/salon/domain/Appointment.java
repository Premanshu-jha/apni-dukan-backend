package in.apnidukan.salon.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of appointments: a booking, a walk-in or a block. Read and written with plain SQL (AppointmentStore),
 * because the database decides the races here (the no-overlap rule, ON CONFLICT, conditional updates), and every
 * change is logged in appointment_events.
 *
 * @param customerId    bookings only: who booked
 * @param bookingNo     bookings only, e.g. SB7K3Q9X, shown to the customer and the salon
 * @param guestName     walk-ins only, optional
 * @param startCode     bookings only: the 4 digits the customer shows at the salon; never sent to salon screens
 * @param startedWithCode null until started; false when staff used "Start without code"
 * @param closureId     CLOSED blocks only: groups one closed day's rows
 * @param createdBy     who made it (the customer, or the salon person who added the walk-in or block)
 * @param requestedStaffId bookings only: the barber the customer asked for; null = any barber. It stays when the salon
 *                      gives the booking to someone else (staffId is who it is with now)
 * @param lateBookingId walk-ins only: the missed booking its customer came late to; null for any other
 * @param womanChosen   bookings only: who they asked for was told to customers as a woman then
 * @param womanYesId    the one the salon gave such a booking to, saying the customer agreed
 * @param askedName     of whom they chose, once her profile (requestedStaffId) is somebody else's; null: she is still there
 * @param askedPerson   with askedName: that person's number (SalonStaff.person)
 * @param byPhone       walk-ins only: written down by the salon for somebody who phoned, for a time still to come
 * @param otherPersonId the one it is with (staffId) became somebody else after it came to them; else null, or an earlier staffId
 */
public record Appointment(UUID id, UUID shopId, UUID staffId, AppointmentKind kind, BlockType blockType,
                          UUID closureId, UUID customerId, String bookingNo, String guestName,
                          String startCode, Instant startsAt, Instant endsAt, AppointmentStatus status,
                          Instant startedAt, Boolean startedWithCode, String cancelReason, UUID createdBy,
                          UUID clientRequestId, Instant createdAt, Instant updatedAt, UUID requestedStaffId,
                          UUID barberKeptId, UUID lateBookingId, boolean womanChosen, UUID womanYesId,
                          String askedName, UUID otherPersonId, Integer askedPerson, boolean byPhone) {

    /** Not from a missed booking. */
    public Appointment(UUID id, UUID shopId, UUID staffId, AppointmentKind kind, BlockType blockType,
                       UUID closureId, UUID customerId, String bookingNo, String guestName,
                       String startCode, Instant startsAt, Instant endsAt, AppointmentStatus status,
                       Instant startedAt, Boolean startedWithCode, String cancelReason, UUID createdBy,
                       UUID clientRequestId, Instant createdAt, Instant updatedAt, UUID requestedStaffId,
                       UUID barberKeptId) {
        this(id, shopId, staffId, kind, blockType, closureId, customerId, bookingNo, guestName, startCode, startsAt,
                endsAt, status, startedAt, startedWithCode, cancelReason, createdBy, clientRequestId, createdAt,
                updatedAt, requestedStaffId, barberKeptId, null, false, null, null, null, null, false);
    }

    /** Nobody in particular asked for: a walk-in, a block, or a booking with any barber. */
    public Appointment(UUID id, UUID shopId, UUID staffId, AppointmentKind kind, BlockType blockType,
                       UUID closureId, UUID customerId, String bookingNo, String guestName,
                       String startCode, Instant startsAt, Instant endsAt, AppointmentStatus status,
                       Instant startedAt, Boolean startedWithCode, String cancelReason, UUID createdBy,
                       UUID clientRequestId, Instant createdAt, Instant updatedAt) {
        this(id, shopId, staffId, kind, blockType, closureId, customerId, bookingNo, guestName, startCode, startsAt,
                endsAt, status, startedAt, startedWithCode, cancelReason, createdBy, clientRequestId, createdAt,
                updatedAt, null, null);
    }

    /**
     * The customer asked for a barber, the booking is with someone else now (the salon gave it away, or gave that profile to somebody
     * else), and they haven't said they keep it with him.
     */
    public boolean barberChanged() {
        return requestedStaffId != null && !withWhomTheyAsked() && !staffId.equals(barberKeptId);
    }

    /**
     * The customer chose a woman, and the salon gave the booking to somebody else on its word that they agreed; they haven't said so
     * themselves ("Keep it"). Missing or cancelling it then never counts against them.
     */
    public boolean givenOnSalonsWord() {
        return womanChosen && staffId.equals(womanYesId) && barberChanged();
    }

    /** They asked for somebody by name whose profile is another person's now. */
    public boolean askedForIsGone() {
        return askedName != null;
    }

    /** With the very person they asked for by name. */
    public boolean withWhomTheyAsked() {
        return isWhomTheyAsked(staffId);
    }

    /** Whether this is the one they asked for by name, and still the same person. */
    public boolean isWhomTheyAsked(UUID who) {
        return who.equals(requestedStaffId) && askedName == null;
    }

    /** They chose a woman, and the profile it is with was given to somebody else; they haven't kept it, nor chosen anybody since. */
    public boolean becameSomebodyElse() {
        return womanChosen && staffId.equals(otherPersonId) && barberChanged();
    }

    /** A miss never counts against them: whom they chose isn't there, and all they have is the salon's word, or nothing at all. */
    public boolean missNeverCounts() {
        return givenOnSalonsWord() || becameSomebodyElse();
    }

    public Interval time() {
        return new Interval(startsAt, endsAt);
    }

    public boolean isBooking() {
        return kind == AppointmentKind.BOOKING;
    }

    /** The same booking with another booking number (its first one was already taken). */
    public Appointment withBookingNo(String number) {
        return new Appointment(id, shopId, staffId, kind, blockType, closureId, customerId, number, guestName,
                startCode, startsAt, endsAt, status, startedAt, startedWithCode, cancelReason, createdBy,
                clientRequestId, createdAt, updatedAt, requestedStaffId, barberKeptId, lateBookingId,
                womanChosen, womanYesId, askedName, otherPersonId, askedPerson, byPhone);
    }

    /** The same booking, of a customer who chose a woman (or not). */
    public Appointment withWomanChosen(boolean chosen) {
        return new Appointment(id, shopId, staffId, kind, blockType, closureId, customerId, bookingNo, guestName,
                startCode, startsAt, endsAt, status, startedAt, startedWithCode, cancelReason, createdBy,
                clientRequestId, createdAt, updatedAt, requestedStaffId, barberKeptId, lateBookingId, chosen, womanYesId, askedName,
                otherPersonId, askedPerson, byPhone);
    }

    /** This walk-in, for the customer who came late to that booking. */
    public Appointment forLate(UUID bookingId) {
        return new Appointment(id, shopId, staffId, kind, blockType, closureId, customerId, bookingNo, guestName,
                startCode, startsAt, endsAt, status, startedAt, startedWithCode, cancelReason, createdBy,
                clientRequestId, createdAt, updatedAt, requestedStaffId, barberKeptId, bookingId,
                womanChosen, womanYesId, askedName, otherPersonId, askedPerson, byPhone);
    }

    /** This walk-in, for somebody who phoned. */
    public Appointment phoned() {
        return new Appointment(id, shopId, staffId, kind, blockType, closureId, customerId, bookingNo, guestName,
                startCode, startsAt, endsAt, status, startedAt, startedWithCode, cancelReason, createdBy,
                clientRequestId, createdAt, updatedAt, requestedStaffId, barberKeptId, lateBookingId,
                womanChosen, womanYesId, askedName, otherPersonId, askedPerson, true);
    }
}

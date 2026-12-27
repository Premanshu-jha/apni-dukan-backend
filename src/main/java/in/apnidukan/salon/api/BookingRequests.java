package in.apnidukan.salon.api;

import in.apnidukan.salon.domain.BlockType;
import in.apnidukan.salon.domain.PaidMore;
import in.apnidukan.salon.domain.RatingTag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Request bodies for bookings, walk-ins and the salon's daily work. Unknown fields are refused. Times are exact
 * moments in ISO-8601, e.g. "2026-11-10T13:00:00Z" (6:30 PM in India); the app shows them in India time.
 */
public final class BookingRequests {

    private BookingRequests() {
    }

    /**
     * Book online. Send an Idempotency-Key header (a new UUID per booking attempt; the same one when retrying).
     * @param startAt one of the starts from the availability call
     * @param earlierAlert optional: true = tell me if an earlier time opens that day (see EarlierSlotAlerts); left
     *                     out or false = off. Not part of what makes a retry "the same booking"
     */
    /**
     * @param expectedPricePaise optional: the total the app showed (the free time's price, with the reward when
     *                           shown); a different total now is 409 PRICE_CHANGED and nothing is booked
     * @param expectedPriceIsFrom optional: whether the app showed that total as "from" (one of the services chosen has such a price); another
     *                           answer now is 409 PRICE_CHANGED too: a fixed price must not become an open one between looking and booking
     * @param staffId            optional: the barber the customer chose; only he is booked (409 SLOT_TAKEN when his time
     *                           is gone, 409 BARBER_NOT_AVAILABLE when he can't be booked for these services). Left out:
     *                           any barber
     * @param person             optional: the number shown beside that barber's name (BarberCard.person). Another one now: 409 PERSON_CHANGED,
     *                           nothing is booked
     */
    public record Book(@NotNull UUID salonId,
                       @NotEmpty @Size(max = 10) List<@NotNull UUID> serviceIds,
                       @NotNull Instant startAt,
                       Boolean earlierAlert,
                       @PositiveOrZero Long expectedPricePaise,
                       Boolean expectedPriceIsFrom,
                       UUID staffId,
                       Integer person) {
    }

    /** Switch "tell me if an earlier slot opens" on or off for my booking. */
    public record EarlierAlert(@NotNull Boolean on) {
    }

    /**
     * Rate my completed visit (or change my rating, until rateUntil).
     * @param stars   1 to 5
     * @param tags    optional: what went well (ON_TIME, CLEAN, FRIENDLY, SKILLED, GOOD_VALUE); left out = none
     * @param comment optional, up to 300 characters; only the salon sees it. Blank or left out = none
     * @param paidMore optional: "Did you pay more?" (the booking's priceQuestion); only our team sees it. Left out = no answer, also
     *                when there was one. Not asked about this visit: nothing is kept
     */
    public record RateVisit(@NotNull @Min(1) @Max(5) Integer stars,
                            @Size(max = 5) List<@NotNull RatingTag> tags,
                            @Size(max = 300) String comment, PaidMore paidMore) {
    }

    /**
     * My salon preferences: come-back reminders ("Time for your next haircut?") and offer messages from salons I
     * visited. Leave one out (or null) to keep it; at least one is needed (400).
     */
    public record SalonPreferences(Boolean comeBackReminders, Boolean salonOffers) {
    }

    /**
     * Move my booking to another start (from the availability call).
     * @param staffId optional: only with this barber, from now on the one asked for. Left out: the barber it is with
     *                when he is free, else any other
     * @param expectedPricePaise optional: the total the app showed for the new time; when it isn't the price now (an
     *                offer ended meanwhile), 409 PRICE_CHANGED and nothing moves
     * @param anyone  the customer chose a woman before, and now tapped "Anyone", which may be a man. Without it and without staffId such a
     *                booking only goes to women, or stays with whom it is. Also ends the question who serves them, once the salon changed that
     * @param byName  the customer tapped staffId's name for this move. While they haven't answered to a person the salon changed, only then is
     *                that person their choice; an app that fills in whom it is with doesn't answer for them
     * @param person  the number shown beside staffId's name. Another one now: 409 PERSON_CHANGED, nothing moves. Without it nobody is their
     *                choice once the one they asked for is gone
     */
    public record Reschedule(@NotNull Instant startAt, UUID staffId, @PositiveOrZero Long expectedPricePaise, Boolean anyone, Boolean byName,
                             Integer person) {
    }

    /**
     * Add a walk-in: it starts now with a barber who is free now, or (startAt) is kept for a customer who will come
     * back later today at a time he is free. Send an Idempotency-Key header.
     * @param name    optional, the customer's name
     * @param expectedPricePaise optional, the total the screen showed: when the price now differs (an offer started or
     *                           ended since), nothing is added and the answer is 409 PRICE_CHANGED with the new total
     * @param startAt optional: keep this later time today (the barber's next free start from the walk-in options);
     *                null starts it now (the salon tells the customer the time; nothing is sent)
     * @param phone   optional: the customer's mobile number, if they give it at the counter (as the apps' phone
     *                inputs take it: "+91 98480 12345" is fine; 400 INVALID_PHONE otherwise). Kept in
     *                walk_in_contacts and shown to the salon on Customers; never sent anything yet
     * @param whatsappOk optional: true when the customer said yes to WhatsApp from Clozest for this salon (needs the
     *                phone: 400 VALIDATION_FAILED otherwise), recorded with the time, who ticked it and their language;
     *                false: they said no (a yes this salon had for the number ends); left out: the number keeps the yes
     *                (or no) it had at this salon (the tick isn't shown for a number that said yes)
     * @param waWords optional, with whatsappOk true: the version of the tick's words on the screen (today's,
     *                CustomerStore.WORDS_CURRENT, or "2026-12-21": the thank-you; "2026-12-17", today's app: kept, covers nothing any more); left out: the first
     *                words ("V1"). Another value: 400 VALIDATION_FAILED
     * @param birthdayMonth ignored since 21 Dec 2026 (walk-ins' birthdays aren't kept: no wish goes on WhatsApp);
     *                accepted so older apps aren't refused. {@code birthdayDay} too
     * @param lateBookingId optional: her missed online booking here, when she came late and is added from it. In the same
     *                step it stops counting as missed (as "Undo no-show"), for good. One that can't be (undone or linked
     *                already, more than 24 hours old, not a missed booking of this salon): the walk-in is added all the same
     * @param byPhone optional: true writes it down for somebody who phoned, at startAt on any day customers can book online
     *                (then startAt and name are needed, whatsappOk true is refused: nobody saw the tick)
     */
    public record WalkIn(@NotEmpty @Size(max = 10) List<@NotNull UUID> serviceIds,
                         @NotNull UUID staffId,
                         @Size(max = 60) String name,
                         @PositiveOrZero Long expectedPricePaise,
                         Instant startAt,
                         @Size(max = 20) String phone,
                         Boolean whatsappOk,
                         @Size(max = 20) String waWords,
                         Integer birthdayMonth,
                         Integer birthdayDay,
                         UUID lateBookingId,
                         Boolean byPhone) {

        /** A walk-in starting now, as before (tests and older callers). */
        public WalkIn(List<UUID> serviceIds, UUID staffId, String name, Long expectedPricePaise) {
            this(serviceIds, staffId, name, expectedPricePaise, null, null, null, null, null, null, null, null);
        }
    }

    /**
     * Start an appointment. An online booking needs the customer's 4-digit code, or withoutCode = true (owner or
     * helper only, e.g. the customer's phone is dead). Walk-ins need neither.
     */
    public record Start(@Pattern(regexp = "[0-9]{4}") String code, Boolean withoutCode) {
    }

    /**
     * Give the appointment to another barber, same time.
     * @param customerSaidYes the customer chose a woman, was asked, and agreed to this person; needed for anybody customers don't see as a
     *                        woman (409 ASK_CUSTOMER_FIRST), and ignored for every other booking
     */
    public record Reassign(@NotNull UUID staffId, Boolean customerSaidYes) {

        public Reassign(UUID staffId) {
            this(staffId, null);
        }
    }

    /** The salon cancels a booking or a walk-in; the reason is sent to the customer. */
    public record SalonCancel(@NotBlank @Size(min = 2, max = 200) String reason) {
    }

    /** A break (owner, helper, or the barber himself) or leave (owner only). */
    public record AddBlock(@NotNull BlockType type, @NotNull Instant startAt, @NotNull Instant endAt) {
    }

    /** Close the whole salon for a day (India date). */
    public record AddClosure(@NotNull LocalDate date) {
    }

    /** Pause online bookings; until left out = the end of today. */
    public record Pause(Instant until) {
    }

    /** Give or take back walk-in access. */
    public record WalkInAccess(@NotNull Boolean allowed) {
    }

    /** Link a barber's sign-in: his 10-digit mobile number. He then signs in with it as usual. walkIns: he may add walk-ins once he accepts. */
    public record LinkLogin(@NotBlank @Size(max = 20) String phone, Boolean walkIns) {
    }
}

package in.apnidukan.salon.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** "Which number can customers call?" */
public final class PublicNumberViews {

    private PublicNumberViews() {
    }

    /**
     * @param needsAnswer  he never said, or what he said was never confirmed: the card on Today
     * @param sameAsSignIn it is the number he signs in with
     * @param number       the one he chose, confirmed; null: none yet
     * @param waiting      the one he wants instead, not confirmed yet; customers see {@code number} until then
     * @param refused      our team called his landline and it wasn't the salon's: he chooses again
     * @param signInNumber for the first of the two choices
     * @param shown        customers see it: he agreed to the policy that says so too
     * @param bookings     what comes of it for new online bookings
     * @param stopsOn      the first day without them, India's; only with STOP_ON_A_DAY
     * @param takenBack    he wrote to us that he wants none, and our team took it off: he isn't asked again, but may choose one any time
     */
    public record PublicNumber(boolean needsAnswer, boolean sameAsSignIn, String number, boolean landline, WaitingNumber waiting,
                               boolean refused, String signInNumber, boolean shown,
                               Bookings bookings, LocalDate stopsOn, boolean takenBack) {
    }

    /** Whether the salon takes new online bookings, as far as its number goes; a pause or a lapsed plan is said elsewhere. */
    public enum Bookings {
        ON,
        /** On, but from {@code stopsOn} not without a number. */
        STOP_ON_A_DAY,
        /** Off until customers see a number: not in the list; its page, walk-ins and bookings already made go on. */
        STOPPED
    }

    /** @param landline our team calls it; false: a code was sent there */
    public record WaitingNumber(String number, boolean landline) {
    }

    /** One of the two: the number he signs in with, or another one. */
    public record ChooseNumber(Boolean sameAsSignIn, @Size(max = 20) String number, Boolean landline) {
    }

    public record ConfirmNumber(@NotBlank @Pattern(regexp = "\\s*\\d{6}\\s*", message = "must be 6 digits") String code) {
    }

    // ---------- our team ----------

    /**
     * A landline to call once.
     * @param bookings STOPPED: it takes no online bookings until we called; STOP_ON_A_DAY: so from {@code stopsOn}
     * @param stopsOn  null: any other
     * @param couldBeMobile without its 0 it is also how a mobile number looks: ask who has it before anything else, it may be a stranger's
     */
    public record NumberToCall(UUID shopId, String salonName, long shopCode, String number, Instant since, Bookings bookings,
                               LocalDate stopsOn, boolean couldBeMobile) {
    }

    /**
     * A salon's number, as our team sees it.
     * @param shown   what customers see now; null: none
     * @param chosen  the owner chose it for everybody; false with a number: "Show my number" of before
     * @param waiting the one he wants instead, not confirmed yet
     */
    public record TeamNumber(String shown, boolean chosen, boolean sameAsSignIn, boolean landline, WaitingNumber waiting, boolean takenBack,
                             Bookings bookings, LocalDate stopsOn) {
    }

    /**
     * The owner wrote to us that he wants none.
     * @param number the one our team saw, shown or waiting: 409 NUMBER_CHANGED when it isn't that one any more
     * @param note   where he wrote, for our team only
     */
    public record TakeNumberOff(@NotBlank @Size(max = 11) String number, @NotBlank @Size(max = 500) String note) {
    }

    /** @param number the one that was called: 409 NUMBER_CHANGED when the owner chose another one meanwhile */
    public record CalledNumber(@NotBlank @Size(max = 11) String number) {
    }
}

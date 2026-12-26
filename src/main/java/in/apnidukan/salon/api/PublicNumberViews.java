package in.apnidukan.salon.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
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
     */
    public record PublicNumber(boolean needsAnswer, boolean sameAsSignIn, String number, boolean landline, WaitingNumber waiting,
                               boolean refused, String signInNumber, boolean shown) {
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

    /** A landline to call once. */
    public record NumberToCall(UUID shopId, String salonName, long shopCode, String number, Instant since) {
    }

    /** @param number the one that was called: 409 NUMBER_CHANGED when the owner chose another one meanwhile */
    public record CalledNumber(@NotBlank @Size(max = 11) String number) {
    }
}

package in.apnidukan.salon.api;

import in.apnidukan.salon.domain.RegistrationKind;
import in.apnidukan.salon.domain.SalonRegistration;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/** The question about the business's registration: what the owner sends and sees, and the customer's line. */
public final class SalonRegistrationViews {

    private SalonRegistrationViews() {
    }

    /** @param number needed for GST, UDYAM and COMPANY; ignored (never kept) with any other kind */
    public record SetRegistration(@NotNull RegistrationKind kind, @Size(max = 40) String number) {

        /** Without the number: it never goes into a log. */
        @Override
        public String toString() {
            return "SetRegistration[" + kind + "]";
        }
    }

    /**
     * @param waiting    the owner is asked: not answered yet, or he wasn't sure 30 days ago
     * @param kind       his answer; null: none yet (nothing is chosen beforehand)
     * @param askAgainAt when "not sure" is asked again; null otherwise
     * @param shown      the line customers see now
     * @param choices    what he can answer, in the screen's order
     */
    public record OwnerRegistration(boolean waiting, RegistrationKind kind, String number, Instant answeredAt,
                                    Instant askAgainAt, RegistrationShown shown, List<Choice> choices) {

        public OwnerRegistration {
            choices = List.copyOf(choices);
        }

        /** @param saved null: not answered */
        public static OwnerRegistration of(SalonRegistration saved, Instant now) {
            return saved == null ? new OwnerRegistration(true, null, null, null, null, RegistrationShown.of(null), Choice.ALL)
                    : new OwnerRegistration(saved.askAgainAt() != null && !saved.askAgainAt().isAfter(now), saved.kind(),
                            saved.number(), saved.answeredAt(), saved.askAgainAt(), RegistrationShown.of(saved),
                            Choice.ALL);
        }

        /** Without the number: it never goes into a log. */
        @Override
        public String toString() {
            return "OwnerRegistration[" + kind + "]";
        }
    }

    /**
     * @param numberShown its number is asked for, and customers will see it: he is told before he types it
     * @param holdsPan    the number has a PAN inside, so customers will see that too
     */
    public record Choice(RegistrationKind kind, boolean numberShown, boolean holdsPan) {

        static final List<Choice> ALL = Arrays.stream(RegistrationKind.values())
                .map(k -> new Choice(k, k.numbered(), k == RegistrationKind.GST)).toList();
    }

    /**
     * The one line on the salon's page.
     * @param number with GST, UDYAM and COMPANY; null otherwise
     */
    public record RegistrationShown(RegistrationKind.Shown paper, String number) {

        /** @param saved null: not answered */
        public static RegistrationShown of(SalonRegistration saved) {
            return saved == null ? new RegistrationShown(RegistrationKind.Shown.NOT_TOLD, null)
                    : new RegistrationShown(saved.kind().shown(), saved.number());
        }
    }
}

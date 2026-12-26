package in.apnidukan.salon.api;

import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.domain.AppointmentStatus;
import in.apnidukan.salon.domain.CantFindMessage;
import in.apnidukan.salon.domain.CantFindMessage.Answer;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** "I can't find the salon", on the customer's booking and on the salon's day. */
public final class CantFindViews {

    private CantFindViews() {
    }

    public enum State { NONE, SENT, SEEN, COMING_OUT, WILL_CALL, NO_ANSWER, ENDED }

    /**
     * @param canSend      show the button; {@code sendFrom} and {@code sendUntil}: when it may be sent at all
     * @param sentAt       the last time
     * @param noAnswerAt   when we say that nobody answered; null: nothing was sent
     * @param canSendAgain once
     * @param wontCount    missing it won't count, or didn't; also with nothing sent, while the salon says the customer agreed to somebody else,
     *                     and once it was missed without a strike: our team, or the salon, took it away
     * @param canMoveLater it may be moved to a later time although it is too late for that; once a booking
     */
    public record CantFind(State state, boolean canSend, Instant sendFrom, Instant sendUntil, Instant sentAt, Instant seenAt, Instant answeredAt,
                           Instant noAnswerAt, boolean canSendAgain, boolean wontCount, boolean canMoveLater) {

        /** @param m null: nothing was sent; {@code movable}: the salon takes changes now; {@code struck}: a strike stands for it now */
        public static CantFind of(Appointment a, CantFindMessage m, Instant now, boolean movable, boolean struck) {
            CantFind c = of(a, m, now, movable);
            // What stands is what counts, whatever the rules said of it then
            return a.status() != AppointmentStatus.NO_SHOW || c.wontCount() != struck ? c : new CantFind(c.state(), c.canSend(), c.sendFrom(),
                    c.sendUntil(), c.sentAt(), c.seenAt(), c.answeredAt(), c.noAnswerAt(), c.canSendAgain(), !struck, c.canMoveLater());
        }

        private static CantFind of(Appointment a, CantFindMessage m, Instant now, boolean movable) {
            Instant from = a.startsAt().minus(CantFindMessage.FROM);
            Instant until = a.startsAt().plus(CantFindMessage.KEPT);
            boolean open = a.status() == AppointmentStatus.CONFIRMED && now.isBefore(until);
            if (m == null) {
                return new CantFind(State.NONE, open && !now.isBefore(from), from, until, null, null, null, null, false,
                        a.givenOnSalonsWord(), false);
            }
            return new CantFind(open ? state(m, now) : State.ENDED, false, from, until, m.lastSentAt(), m.seenAt(), m.answeredAt(),
                    m.noAnswerAt(), open && m.canSendAgain(now), m.wontCount() || a.givenOnSalonsWord(), open && movable && m.canMoveLater(now));
        }

        private static State state(CantFindMessage m, Instant now) {
            if (m.answer() != null) {
                return m.answer() == Answer.COMING_OUT ? State.COMING_OUT : State.WILL_CALL;
            }
            return m.noAnswer(now) ? State.NO_ANSWER : m.seenAt() != null ? State.SEEN : State.SENT;
        }
    }

    public enum CardState { WAITING, COMING_OUT, WILL_CALL, NOBODY_ANSWERED }

    /**
     * On the salon's day.
     * @param customerPhone  for the owner and helpers only
     * @param answeredBy     a name; null: nobody, or somebody without one
     * @param countsAsMissed whether a miss counts for the customer
     */
    public record CantFindCard(UUID appointmentId, String customerName, String customerPhone, List<String> services, Instant startsAt,
                               Instant keptUntil, Instant sentAt, CardState state, String answeredBy, boolean answeredByMe,
                               boolean canCall, boolean countsAsMissed) {

        public CantFindCard {
            services = List.copyOf(services);
        }
    }

    public record AnswerCantFind(@NotNull Answer answer) {
    }
}

package in.apnidukan.salon.api;

import in.apnidukan.salon.api.SalonPageViews.Decided;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** "Did you pay more?", as our team sees the answers. */
public final class PriceAnswerViews {

    private PriceAnswerViews() {
    }

    /**
     * "4 of 22 said they paid more, last 30 days".
     *
     * @param people  how many different people said yes
     * @param askedAt when we asked the owner; null: not yet
     * @param visits  what the yeses are about, the latest first, at most 20: never who said it
     * @param earlier what we decided before
     */
    public record PriceSalon(UUID shopId, String salonName, long shopCode, int people, int yes, int answers, Instant askedAt,
                             List<PriceVisit> visits, List<Decided> earlier) {
        public PriceSalon {
            visits = List.copyOf(visits);
            earlier = List.copyOf(earlier);
        }
    }

    public record PriceVisit(UUID bookingId, String bookingNo, Instant startsAt, long pricePaise, String services) {
    }

    /** What our team does next. */
    public enum PriceCheckStep {
        /** We asked the owner, in the chat; it stays on the list. */
        ASKED,
        /** It's explained: what was answered up to now doesn't count any more. */
        EXPLAINED,
        /** Look again in 30 days. */
        LATER
    }

    public record DecidePrices(@NotNull PriceCheckStep step, @Size(max = 500) String note) {
    }
}

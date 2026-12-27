package in.apnidukan.salon.api;

import in.apnidukan.common.context.PriceGroup;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A salon's price group, for its owner (/salon/price-group) and for our team (/admin/price-groups). */
public final class PriceGroupViews {

    private PriceGroupViews() {
    }

    /**
     * @param now           null: none; before the salon is live, what it will get
     * @param counted       its services that count, each with its range
     * @param next          where it is going if the prices stay; null: nowhere
     * @param missing       common services that count for its kind and it doesn't have, as our service list names them
     * @param fromPrices    common services it has only with a "from" price, which doesn't count: with one fixed price each would
     * @param bridalOnly    it has no group, no common service, and something for weddings: customers find it by searching
     * @param correctsUntil until then the group follows a changed price at once; null: that is over, or the salon isn't live
     * @param levelsGone    show the "Levels are gone" card, until POST /salon/price-group/levels-gone-seen
     * @param suggestions   prices we think are typed wrong, waiting for the owner's yes or no
     * @param note          what the owner last told us about it; null: nothing
     */
    public record PriceGroupView(PriceGroup now, boolean live, List<CountedService> counted, Next next, List<String> missing,
                                 List<FromService> fromPrices, boolean bridalOnly, Instant correctsUntil, boolean levelsGone,
                                 List<PriceSuggestion> suggestions, NoteView note) {
        public PriceGroupView {
            counted = List.copyOf(counted);
            missing = List.copyOf(missing);
            fromPrices = List.copyOf(fromPrices);
            suggestions = List.copyOf(suggestions);
        }
    }

    /** @param pricePaise where it starts */
    public record FromService(UUID serviceId, String serviceName, long pricePaise) {
    }

    /**
     * @param priceIsFrom always false: a "from" price doesn't count ({@code fromPrices})
     * @param group       the group this price alone would give
     */
    public record CountedService(UUID serviceId, String serviceName, long pricePaise, boolean priceIsFrom, PriceGroup group,
                                 Ranges ranges) {
    }

    /** Below midFromPaise is POCKET, from there MID, from higherFromPaise HIGHER. */
    public record Ranges(long midFromPaise, long higherFromPaise) {
    }

    /** @param group null: to none; {@code on} the India day it moves */
    public record Next(PriceGroup group, LocalDate on) {
    }

    /** "We think Haircut ₹2,000 is typed wrong. Change it to ₹200?" */
    public record PriceSuggestion(UUID id, UUID serviceId, String serviceName, long pricePaise, long suggestedPaise) {
    }

    /** @param answer null while it waits; RIGHT: the group stays, with our reason; CORRECTED: we changed it */
    public record NoteView(String words, Instant at, String answer, String reason) {
    }

    public record TellUs(@NotBlank @Size(max = 500) String words) {
    }

    public record AnswerSuggestion(@NotNull Boolean yes) {
    }

    // ---------- our team ----------

    /** Owners who said their group is wrong, the longest waiting first. */
    public record WaitingNotes(List<WaitingNote> notes, int total) {
        public WaitingNotes {
            notes = List.copyOf(notes);
        }
    }

    public record WaitingNote(UUID id, UUID shopId, String salonName, String words, Instant at, PriceGroupView priceGroup) {
    }

    /**
     * @param history     what happened to it, the latest first, at most 50
     * @param suggestions every price we asked about, the latest first, at most 50
     */
    public record TeamPriceGroup(UUID shopId, String salonName, PriceGroupView priceGroup, List<HistoryLine> history,
                                 List<AskedPrice> suggestions) {
        public TeamPriceGroup {
            history = List.copyOf(history);
            suggestions = List.copyOf(suggestions);
        }
    }

    /**
     * @param kind   FIRST, FOLLOWED (in the 7 days), MOVED (after the 30) or CORRECTED
     * @param byName who corrected it; null for the others, and for somebody who left
     */
    public record HistoryLine(String kind, PriceGroup from, PriceGroup to, String byName, String reason, Instant at) {
    }

    /** @param answer null: waiting; YES, NO, REPLACED by a newer one, or OVER: the price changed without an answer */
    public record AskedPrice(UUID id, UUID serviceId, String serviceName, long oldPaise, long suggestedPaise, String byName,
                             Instant at, String answer, Instant answeredAt) {
    }

    /** @param group null: none */
    public record CorrectGroup(PriceGroup group, @NotBlank @Size(max = 300) String reason) {
    }

    public record GroupIsRight(@NotBlank @Size(max = 300) String reason) {
    }

    /** Every active service of a salon with its price, for our team to ask about. */
    public record TeamPrices(UUID shopId, String salonName, List<TeamPrice> prices) {
        public TeamPrices {
            prices = List.copyOf(prices);
        }
    }

    /**
     * @param asked      the question that waits for the owner; null: none
     * @param lastAnswer what he answered last, YES or NO; null: never
     */
    public record TeamPrice(UUID serviceId, String name, long pricePaise, boolean priceIsFrom, int durationMinutes, WaitingQuestion asked,
                            String lastAnswer) {
    }

    /** @param byName null for somebody who left the team */
    public record WaitingQuestion(UUID id, long suggestedPaise, Instant at, String byName) {
    }

    /** @param pricePaise what we think was meant */
    public record AskPrice(@NotNull @Min(100) @Max(10_000_000) Long pricePaise) {
    }

    /** @param pricePaise what we think was meant */
    public record SuggestPrice(@NotNull UUID serviceId, @NotNull @Min(100) @Max(10_000_000) Long pricePaise) {
    }
}

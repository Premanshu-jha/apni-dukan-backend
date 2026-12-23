package in.apnidukan.salon.api;

import in.apnidukan.common.context.MessageCards;
import in.apnidukan.salon.domain.CardDid;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardLine;
import in.apnidukan.salon.domain.CardOffReason;
import in.apnidukan.salon.domain.CardSalon;
import in.apnidukan.salon.domain.PrivateTotal;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.domain.SocialLink;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A salon's own cards: what the owner sends and sees, the customer's card, and our team's list. */
public final class SalonOwnCardViews {

    private SalonOwnCardViews() {
    }

    // ---------- the owner ----------

    /**
     * The whole card, as "Use this" saves it.
     * @param design      its number (CardDesign)
     * @param line        a ready line; not together with words
     * @param words       his own words
     * @param photoFileId one of OwnerCards.photos; null: none
     * @param madeWithAi  of the photo; null: false
     * @param showPhone   null: false
     * @param link        as he typed it; null or empty: none
     * @param on          null: true
     */
    public record SetCard(@NotNull Integer design, CardLine line, @Size(max = 400) String words, UUID photoFileId,
                          Boolean madeWithAi, Boolean showPhone, @Size(max = 2000) String link, Boolean on) {
    }

    public record SetOn(@NotNull Boolean on) {
    }

    public record TypedLink(@NotNull @Size(max = 2000) String link) {
    }

    /**
     * @param sends     the salon's plan has these messages now
     * @param canChoose he may choose a card or turn one on
     * @param photos    the salon's approved photos, the front one first
     * @param salonKind what decides the ready lines he may choose
     * @param services  what the line SERVICES names now
     * @param bridal    whether the line BRIDAL is true of the salon
     */
    public record OwnerCards(boolean sends, boolean canChoose, List<OwnerCard> cards, List<Photo> photos,
                             CardSalon salonKind, List<String> services, boolean bridal) {
        public OwnerCards {
            cards = List.copyOf(cards);
            photos = List.copyOf(photos);
            services = List.copyOf(services);
        }
    }

    public record Photo(UUID fileId, String url, boolean front) {
    }

    /** What happens with a card now; the first that is true, in this order. */
    public enum CardState {
        /** He hasn't chosen one. */
        NONE,
        TAKEN_OFF,
        /** Not used yet: for words and pictures that are checked first. */
        CHECKING,
        REFUSED,
        /** He stopped it. */
        OFF,
        /** The salon wasn't approved yet. */
        NOT_LIVE,
        /** Suspended, or being checked again. */
        OFF_THE_APP,
        /** The salon's plan doesn't have these messages. */
        PLAN,
        /** No service of his brings a reminder. */
        REMINDERS_OFF,
        /** It goes with every message. */
        ON
    }

    /**
     * @param card       null: none chosen
     * @param check      SalonCard.Check of the card; null without one
     * @param last30Days null without a card
     */
    public record OwnerCard(CardKind kind, CardState state, Instant onSince, SalonCard.Check check, TakenOff takenOff,
                            CardView card, Totals last30Days) {
    }

    public record TakenOff(Instant at, CardOffReason reason) {
        public static TakenOff of(SalonCard.TakenOff t) {
            return t == null ? null : new TakenOff(t.at(), t.reason());
        }
    }

    /**
     * @param photoUrl  the photo that goes out: the chosen one, or the front one when that isn't there any more
     * @param photoGone the chosen one isn't there any more
     */
    public record CardView(int design, CardLine line, String words, UUID photoFileId, String photoUrl,
                           boolean photoGone, boolean madeWithAi, boolean showPhone, SocialLink link) {
    }

    /** People in the last 30 days; the last three null on the birthday card. */
    public record Totals(Total shownTo, Total opened, Total openedLink, Total tappedCall, Total booked) {
    }

    /** @param count rounded down (PrivateTotal); null below 5, 0 included */
    public record Total(Integer count, boolean fewerThan5) {
        public static Total of(int people) {
            int step = PrivateTotal.step(people);
            return step == 0 ? new Total(null, true) : new Total(step, false);
        }
    }

    // ---------- the customer ----------

    /** MessageCards.MessageCard, and what only the full screen shows. */
    public record OpenedCard(UUID id, CardKind kind, boolean available, Integer design, String line, String words,
                             List<String> services, String photoUrl, boolean madeWithAi, MessageCards.Salon salon, SocialLink link,
                             String phone, boolean reported) {
        public OpenedCard {
            services = List.copyOf(services);
        }
    }

    public record SeenCards(@NotEmpty @Size(max = 50) List<@NotNull @Valid SeenCard> cards) {
        public SeenCards {
            cards = cards == null ? null : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(cards));
        }
    }

    public record SeenCard(@NotNull UUID id, @NotNull CardDid what) {
    }

    public enum ReportReason {
        /** "This picture, video or page isn't right to show". */
        NOT_RIGHT,
        SOMETHING_ELSE
    }

    public record Report(@NotNull ReportReason reason, @Size(max = 1000) String message) {
    }

    public record Reported(boolean reported) {
    }

    // ---------- our team ----------

    /** @param reports how many people told us about it; never who */
    public record TeamCard(UUID id, UUID shopId, String salonName, long shopCode, CardKind kind, int design,
                           CardLine line, String words, String photoUrl, boolean madeWithAi, SocialLink link, boolean current, boolean on,
                           Instant createdAt, TakenOff takenOff, int reports, Instant lastReportAt) {
    }

    public record TakeOff(@NotNull CardOffReason reason) {
    }
}

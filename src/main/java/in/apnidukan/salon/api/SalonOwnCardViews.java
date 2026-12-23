package in.apnidukan.salon.api;

import in.apnidukan.common.context.MessageCards;
import in.apnidukan.salon.api.BookingResponses.SalonSummary;
import in.apnidukan.salon.api.SalonWebPageViews.WebService;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardDid;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardLine;
import in.apnidukan.salon.domain.CardOffReason;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.CardSalon;
import in.apnidukan.salon.domain.PrivateTotal;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.domain.SocialLink;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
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
     * @param photoFileId one of OwnerCards.photos, or for design 0 his own picture (POST /files, CARD_PHOTO); null: none
     * @param madeWithAi  of the photo; null: false
     * @param showPhone   null: false
     * @param link        as he typed it; null or empty: none
     * @param on          null: true
     * @param services    of design 21 (CardDesign.PRICES) only: one to three of the salon's services
     */
    public record SetCard(@NotNull Integer design, CardLine line, @Size(max = 400) String words, UUID photoFileId,
                          Boolean madeWithAi, Boolean showPhone, @Size(max = 2000) String link, Boolean on,
                          @Size(max = CardContent.MOST_PRICES) List<@NotNull UUID> services) {
        public SetCard {
            services = services == null ? List.of() : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(services));
        }
    }

    public record SetOn(@NotNull Boolean on) {
    }

    public record SetPhone(@NotNull Boolean showPhone) {
    }

    public record TypedLink(@NotNull @Size(max = 2000) String link) {
    }

    /**
     * @param sends     the salon's plan has these messages now
     * @param canChoose he may choose a card for his messages or turn one on; for each card: OwnerCard.canChoose
     * @param photos    the salon's approved photos, the front one first
     * @param salonKind what decides the ready lines he may choose
     * @param services  what the line SERVICES names now
     * @param bridal    whether the line BRIDAL is true of the salon
     * @param own       whether he may add a new picture or new words of his own now
     * @param prices    the services he may show the prices of (those somebody does), at their prices now, in his own order
     * @param pricesOn  India's day they are of
     */
    public record OwnerCards(boolean sends, boolean canChoose, List<OwnerCard> cards, List<Photo> photos,
                             CardSalon salonKind, List<String> services, boolean bridal, OwnAllowed own,
                             List<WebService> prices, LocalDate pricesOn) {
        public OwnerCards {
            prices = List.copyOf(prices);
            cards = List.copyOf(cards);
            photos = List.copyOf(photos);
            services = List.copyOf(services);
        }
    }

    /** New own pictures and words; those already checked can be used whatever it says. */
    public enum OwnAllowed {
        YES,
        /** Switched off for everyone. */
        OFF,
        /** Too many refused: until our team allows it. */
        STOPPED,
        /** As many checks as a salon has in a day, or in 30 days. */
        DAY_LIMIT,
        MONTH_LIMIT
    }

    public record Photo(UUID fileId, String url, boolean front) {
    }

    /** What happens with a card now; the first that is true, in this order. */
    public enum CardState {
        /** He hasn't chosen one. */
        NONE,
        TAKEN_OFF,
        /** Customers told us about it: nobody sees it until our team has looked; his messages go with words only. */
        HIDDEN,
        /** He has no card yet, and his first one ({@code next}) is being checked. */
        CHECKING,
        /** The same, and it was refused. */
        REFUSED,
        /** He stopped it. */
        OFF,
        /** The salon wasn't approved yet. */
        NOT_LIVE,
        /** Suspended, or being checked again. */
        OFF_THE_APP,
        /** The salon's plan doesn't have these messages, or the ad. */
        PLAN,
        /** No service of his brings a reminder. */
        REMINDERS_OFF,
        /** The ad only: online bookings are paused; it is shown again by itself. */
        PAUSED,
        /** The ad only: nobody could book, as nobody works there with hours and a service. */
        NOT_BOOKABLE,
        /** It goes with every message; an ad: people near him get it in turn. */
        ON
    }

    /**
     * @param card       the one he has now; null: none
     * @param next       what he chose last while it is being checked, or refused; the card he has now goes on meanwhile
     * @param check      SalonCard.Check of the card; null without one
     * @param last30Days null without a card
     * @param canChoose  the plan has this card, or the salon's trial is still to come
     * @param fewPeople  the ad only: fewer than 100 people have seen it in those 30 days, or he has none
     * @param tryAnother the ad only: 100 people or more saw it as it looks now, and fewer than 5 of them then booked
     */
    public record OwnerCard(CardKind kind, CardState state, Instant onSince, SalonCard.Check check, TakenOff takenOff,
                            CardView card, NextCard next, Totals last30Days, boolean canChoose, boolean fewPeople,
                            boolean tryAnother) {
    }

    /**
     * @param state       CHECKING or REFUSED
     * @param withOurTeam a person decides: by tomorrow, not in minutes
     * @param afterApproval it is checked once the salon is approved
     * @param goesOn      it goes with the messages as soon as it is checked
     * @param refused     why; null while it is being checked
     * @param canAsk      "Is this a mistake?" can be asked, once
     */
    public record NextCard(SalonCard.Check state, boolean withOurTeam, boolean afterApproval, boolean goesOn, Refused refused, boolean canAsk,
                           Instant since, CardView card) {
    }

    public record Refused(CardPart part, CardRefusal reason) {
    }

    public record TakenOff(Instant at, CardOffReason reason) {
        public static TakenOff of(SalonCard.TakenOff t) {
            return t == null ? null : new TakenOff(t.at(), t.reason());
        }
    }

    /**
     * @param photoUrl  the photo that goes out: the chosen one, or the front one when that isn't there any more
     * @param photoGone the chosen one isn't there any more
     * @param services  of design 21: whose prices it shows now, among OwnerCards.prices
     */
    public record CardView(int design, CardLine line, String words, UUID photoFileId, String photoUrl,
                           boolean photoGone, boolean madeWithAi, boolean showPhone, SocialLink link,
                           List<UUID> services) {
        public CardView {
            services = List.copyOf(services);
        }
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
        /** Of an ad: "The price or the salon isn't as shown". */
        NOT_AS_SHOWN,
        SOMETHING_ELSE
    }

    public record Report(@NotNull ReportReason reason, @Size(max = 1000) String message) {
    }

    public record Reported(boolean reported) {
    }

    // ---------- ads ----------

    /**
     * A salon's ad as people near it see it.
     * @param id        of this version of the card: for opening, counting and telling us
     * @param salon     as in the salon list: distance, rating, next free time
     * @param salonKind the look of designs 20 and 21
     * @param prices    of design 21, at this moment; one that is lower in an offer has it with the lowest price before it
     * @param pricesOn  of design 21: India's day these prices are of, for a picture that is shared ("Prices on ..."); else null
     * @param photoUrl  null: none
     * @param seen      they saw it before
     */
    public record AdView(UUID id, SalonSummary salon, CardSalon salonKind, int design, CardLine line, String words,
                         List<WebService> prices, LocalDate pricesOn, String photoUrl, boolean madeWithAi, boolean seen) {
        public AdView {
            prices = List.copyOf(prices);
        }
    }

    /**
     * @param ad   null: none here now
     * @param more there are others ("See all")
     */
    public record HomeAd(AdView ad, boolean more) {
    }

    /**
     * @param asOf  for the next page, with the last ad's salon
     * @param more  there is a next page
     */
    public record AdPage(List<AdView> ads, Instant asOf, boolean more) {
        public AdPage {
            ads = List.copyOf(ads);
        }
    }

    /**
     * @param available it is still the salon's ad; else {@code ad}, {@code link} and {@code phone} are null
     */
    public record OpenedAd(UUID id, boolean available, MessageCards.Salon salon, AdView ad, SocialLink link, String phone,
                           boolean reported) {
    }

    public record Hidden(boolean hidden) {
    }

    // ---------- our team ----------

    /**
     * @param reports how many people told us about it; never who
     * @param fineAt  when our team last put its reports away as fine; null: never
     * @param hiddenAt since when nobody sees it, until we take it off or say it is fine; null: it isn't hidden
     */
    public record TeamCard(UUID id, UUID shopId, String salonName, long shopCode, CardKind kind, int design,
                           CardLine line, String words, String photoUrl, boolean madeWithAi, SocialLink link, boolean current, boolean on,
                           Instant createdAt, TakenOff takenOff, int reports, Instant lastReportAt, Instant fineAt, Instant hiddenAt) {
    }

    /**
     * @param total how many cards wait in all, on every page
     * @param page  from 1
     */
    public record TeamCards(List<TeamCard> cards, int total, int page, int perPage) {
        public TeamCards {
            cards = List.copyOf(cards);
        }
    }

    /**
     * What our team decides about a card's own picture or words.
     * @param why      ASKED, NO_ANSWER, SPEAKS, QR_CODE, TAKEN_OFF or HIDDEN (CardCheck.WhyPerson)
     * @param hidden   nobody has looked at the picture, or it was refused as indecent or violent: no link here, only after a
     *                 deliberate tap (POST .../show); then photoUrl is null
     * @param refused  what the check said, when he asked about it
     * @param checked  the parts to look at; the others were fine before
     */
    public record TeamCheck(UUID id, UUID shopId, String salonName, long shopCode, CardKind kind,
                            CardCheck.WhyPerson why, Refused refused, List<CardPart> checked, String photoUrl, boolean hidden,
                            String words, boolean madeWithAi, Instant createdAt, Instant since) {
        public TeamCheck {
            checked = List.copyOf(checked);
        }
    }

    /**
     * @param stopped salons that can't use own pictures and words until they are allowed again
     * @param locked  pictures locked away, for super admins only (else empty): where each lies, never a link
     * @param usdSpentToday what the checks cost today, of {@code usdPerDay}; over it they wait until tomorrow
     * @param problem CREDIT, KEY or MODEL while the AI refuses our account; null: none
     */
    public record TeamChecks(boolean on, List<TeamCheck> checks, List<StoppedSalon> stopped,
                             List<LockedPicture> locked, BigDecimal usdSpentToday,
                             BigDecimal usdPerDay, boolean limitReached, String problem) {
        public TeamChecks {
            checks = List.copyOf(checks);
            stopped = List.copyOf(stopped);
            locked = List.copyOf(locked);
        }
    }

    /**
     * @param refusals with the times our team took a picture or words of his off
     * @param locked   a picture is locked away: only a super admin can end that, by the written procedure
     */
    public record StoppedSalon(UUID shopId, String salonName, long shopCode, int refusals, boolean locked) {
    }

    /**
     * @param why        CHILD, NO_LOOK or TEAM (CardCheck.WhyLocked)
     * @param storageKey where its bytes lie, for whoever the written procedure names
     */
    public record LockedPicture(UUID pictureId, UUID shopId, String salonName, long shopCode, CardCheck.WhyLocked why,
                                Instant lockedAt, String storageKey) {
    }

    /** @param why what was decided, and by whom: kept with the lock */
    public record Unlock(@NotBlank @Size(max = 500) String why) {
    }

    public record TeamPicture(String photoUrl) {
    }

    /** @param madeWithAi the picture must say so, though he didn't; null: no */
    public record TeamYes(Boolean madeWithAi) {
    }

    public record TeamNo(@NotNull CardPart part, @NotNull CardRefusal reason) {
    }

    /** @param lastReportAt as the list gave it, also when it gave null: what came later wasn't looked at */
    public record Fine(Instant lastReportAt) {
    }

    public record TakeOff(@NotNull CardOffReason reason) {
    }
}

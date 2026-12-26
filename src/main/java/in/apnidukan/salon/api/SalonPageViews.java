package in.apnidukan.salon.api;

import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.ShownPhotos;
import in.apnidukan.salon.api.PublicNumberViews.TeamNumber;
import in.apnidukan.salon.api.BookingResponses.SalonDetails;
import in.apnidukan.salon.api.BookingResponses.SalonService;
import in.apnidukan.salon.domain.CardCheck.WhyPerson;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.GoodToKnow;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** "Your salon's page": what an owner tells customers of his salon, and what our team decides about it. */
public final class SalonPageViews {

    private SalonPageViews() {
    }

    // ---------- the owner ----------

    /**
     * @param version     send it back with every save: 409 PAGE_CHANGED when somebody saved in between, or our team decided
     * @param readyLine   ready1 to ready5; null: none, or his own words
     * @param ownWords    what customers read now
     * @param newWords    his words that wait for their check or were refused; customers see what is above meanwhile
     * @param goodToKnow  his ticks, without WOMEN_STAFF
     * @param canTick     the ticks that fit his kind of salon
     */
    public record PageView(long version, String readyLine, String ownWords, NewWords newWords, List<UUID> knownFor,
                           List<GoodToKnow> goodToKnow, List<GoodToKnow> canTick, WomenStaff womenStaff, String landmark) {
        public PageView {
            knownFor = List.copyOf(knownFor);
            goodToKnow = List.copyOf(goodToKnow);
            canTick = List.copyOf(canTick);
        }
    }

    /**
     * @param state   CHECKING, or REFUSED with its reason
     * @param waitsForApproval nobody checks them before the salon's first approval
     */
    public record NewWords(String words, State state, CardRefusal reason, boolean waitsForApproval) {
        public enum State { CHECKING, REFUSED }
    }

    /**
     * @param state     ON, OFF, HIDDEN (our team looks at a complaint: nothing can be changed until then) or STOPPED (we took it
     *                  off: write to us)
     * @param staffIds  who is ticked, also while it is hidden
     * @param offBecause the name of who was switched off last, while it is off because of that; else null
     * @param reply     what he answered to the complaint; null: nothing yet
     */
    public record WomenStaff(State state, List<UUID> staffIds, String offBecause, String reply, Instant repliedAt) {
        public enum State { ON, OFF, HIDDEN, STOPPED }

        public WomenStaff {
            staffIds = List.copyOf(staffIds);
        }
    }

    /** One of the two, or neither: nothing any more. */
    public record SetSays(@NotNull Long version, @Pattern(regexp = "ready[1-5]", message = "isn't one of the ready lines") String readyLine,
                          @Size(max = 200) String ownWords) {
    }

    /** @param serviceIds at most 3 of the salon's active services, each once, in the order to show them */
    public record SetKnownFor(@NotNull Long version, @NotNull @Size(max = 3) List<@NotNull UUID> serviceIds) {
    }

    /** @param womenStaff null: stays as it is */
    public record SetGoodToKnow(@NotNull Long version, @NotNull @Size(max = 10) List<@NotNull GoodToKnow> goodToKnow,
                                @jakarta.validation.Valid SetWomen womenStaff) {
    }

    /**
     * @param staffIds everybody who is ticked now; empty: off
     * @param saidYes  each of them said yes to customers seeing it; needed when somebody is new among them
     */
    public record SetWomen(@NotNull @Size(max = 50) List<@NotNull UUID> staffIds, Boolean saidYes) {
    }

    /** @param landmark null or blank: none any more */
    public record SetLandmark(@NotNull Long version, @Size(max = 200) String landmark) {
    }

    public record Reply(@NotBlank @Size(max = 500) String words) {
    }

    /** The salon's page and its services exactly as the customer app gets them (GET /salons/{id}, /salons/{id}/services). */
    public record SalonAsCustomer(SalonDetails salon, List<SalonService> services) {
        public SalonAsCustomer {
            services = List.copyOf(services);
        }
    }

    // ---------- our team ----------

    /** How much waits, for the numbers beside "Salon checks". {@code photos}: told us of, and left by the check, together. */
    public record WaitingCounts(int photos, int words, int womenStaff, int numbers, int prices) {
    }

    /**
     * Own words a person must decide on.
     *
     * @param why ASKED can't be: only photos can be asked about
     */
    public record TeamWords(UUID id, UUID shopId, String salonName, long shopCode, String words, WhyPerson why, Instant since) {
    }

    public record NoWords(@NotNull CardRefusal reason) {
    }

    /**
     * @param complaint what we were told; never who said it
     * @param stopped   we took it off, and he can't tick it until we allow it (POST back)
     */
    public record TeamWomen(UUID shopId, String salonName, SalonCategory category, WomenStaff.State state, List<TickedWoman> women,
                            String complaint, Instant hiddenAt, String reply, Instant repliedAt, List<Decided> decisions) {
        public TeamWomen {
            women = List.copyOf(women);
            decisions = List.copyOf(decisions);
        }
    }

    /** @param saidYesAt when the owner told us she said yes */
    public record TickedWoman(UUID staffId, String name, Instant saidYesAt) {
    }

    /** @param byName null for somebody who left the team */
    public record Decided(String about, UUID item, String decision, String byName, String note, Instant at) {
    }

    /** @param status DRAFT, PENDING_VISIT, APPROVED, SUSPENDED or CLOSED */
    public record FoundSalon(UUID shopId, String salonName, long shopCode, String area, String city, String status) {
    }

    /**
     * What a salon tells customers, for our team: as the owner reads it, with names instead of ids.
     *
     * @param newWords   own words that wait for their check, or were refused; null: none
     * @param womenStaff its state; who is ticked is in TeamWomen
     */
    public record TeamPage(UUID shopId, String salonName, long shopCode, String status, TeamNumber number, String readyLine, String ownWords,
                           NewWords newWords, List<String> knownFor, List<GoodToKnow> goodToKnow, WomenStaff.State womenStaff,
                           String landmark) {
        public TeamPage {
            knownFor = List.copyOf(knownFor);
            goodToKnow = List.copyOf(goodToKnow);
        }
    }

    /** For one of the staff about herself. @param salonName null: works in no salon */
    public record ShownAsWoman(boolean shown, String salonName) {
    }

    /**
     * @param kind      FRONT or INSIDE
     * @param url       null for one that is locked or kept out of use, or for a moment, when the file just went
     * @param shown     customers see it now; false: it waits for us, was sent back, or we took it off
     * @param locked    nobody gets it any more
     * @param keptUntil we took it off after it was up: out of everybody's reach until then; null: neither
     */
    public record ShopPhoto(UUID id, String kind, String url, boolean shown, boolean locked, Instant keptUntil) {
    }

    public record LockShopPhoto(@NotBlank @Size(max = 300) String note) {
    }

    public record TakeShopPhotoOff(@NotNull ShownPhotos.Why reason, @NotBlank @Size(max = 300) String note) {
    }

    /** @param landmark the words our team saw */
    public record TakeLandmarkOff(@NotBlank @Size(max = 60) String landmark, @NotBlank @Size(max = 500) String note) {
    }

    /** @param words what we were told, for our team only; without the customer's name or number */
    public record HideWomen(@NotBlank @Size(max = 500) String words) {
    }

    public record Note(@NotBlank @Size(max = 500) String note) {
    }
}

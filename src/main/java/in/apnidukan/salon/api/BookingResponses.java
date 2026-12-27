package in.apnidukan.salon.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.domain.AppointmentCursor;
import in.apnidukan.salon.domain.AppointmentKind;
import in.apnidukan.salon.domain.AppointmentStatus;
import in.apnidukan.salon.domain.BlockType;
import in.apnidukan.salon.domain.CancelReasonCode;
import in.apnidukan.salon.domain.GoodToKnow;
import in.apnidukan.salon.domain.PaidMore;
import in.apnidukan.salon.domain.PublicPage;
import in.apnidukan.salon.api.CantFindViews.CantFind;
import in.apnidukan.salon.api.CantFindViews.CantFindCard;
import in.apnidukan.salon.api.SalonOfferResponses.OfferPriceView;
import in.apnidukan.salon.api.SalonOfferResponses.OfferView;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.RatingTag;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonTime;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** What the booking, walk-in and daily-work endpoints return. Times are exact moments (ISO-8601, UTC). */
public final class BookingResponses {

    private BookingResponses() {
    }

    /**
     * A service of a booking or walk-in, as booked.
     * @param pricePaise     what the customer pays (with an offer: the offer price; with a loyalty reward: the
     *                       reward price)
     * @param listPricePaise the price before the salon's offer or the loyalty reward; null if it was booked at its
     *                       own price
     * @param pricedAs       OFFER (the salon's offer), LOYALTY (a Pro loyalty reward: Loyalty) or LIST (its own price)
     * @param loyaltyPercent the reward's percent on a line priced with a loyalty reward (every read); null otherwise
     * @param offerPrice     booked with the salon's offer: its lowest price before that offer, and whether what is paid
     *                       is really lower; null otherwise
     */
    public record ServiceLine(UUID serviceId, String name, int durationMinutes, long pricePaise,
                              boolean priceIsFrom, Long listPricePaise, String pricedAs, Integer loyaltyPercent,
                              OfferPriceView offerPrice) {

        public static List<ServiceLine> from(List<BookedService> services) {
            return services.stream()
                    .map(s -> new ServiceLine(s.serviceId(), s.name(), s.durationMin(), s.pricePaise(),
                            s.priceIsFrom(), s.listPricePaise(), pricedAs(s), null, OfferPriceView.of(s)))
                    .toList();
        }

        /** OFFER, LOYALTY or LIST: a list price kept without an offer is a loyalty reward's (Loyalty.price). */
        static String pricedAs(BookedService s) {
            return s.offerId() != null ? "OFFER" : s.listPricePaise() != null ? "LOYALTY" : "LIST";
        }

        /** The same lines with the reward's percent on those priced with it. */
        static List<ServiceLine> withLoyalty(List<ServiceLine> lines, Integer percent) {
            return percent == null ? lines : lines.stream().map(l -> "LOYALTY".equals(l.pricedAs())
                    ? new ServiceLine(l.serviceId(), l.name(), l.durationMinutes(), l.pricePaise(), l.priceIsFrom(),
                    l.listPricePaise(), l.pricedAs(), percent, l.offerPrice()) : l).toList();
        }
    }

    // ---------- customer side ----------

    /**
     * A salon in the list near the customer: everything its card shows.
     * @param photoUrl      the salon's photo, a link valid for at least 15 more minutes; null if none
     * @param rating        its customers' ratings (average only from 5 ratings on: the card shows "New" before)
     * @param topServices   its first 3 services (the salon's order) that a barber does, with prices
     * @param serviceCount  how many such services in all (the card shows "+5 more")
     * @param today         today's opening hours; null if closed today or the salon hasn't set hours
     * @param openNow       true while open right now; false if closed now (or all day); null if no hours are set
     * @param closedToday   true on its weekly off or a closed day (holiday)
     * @param registered    always false since December 2026: salons need no licence, and older apps then show no badge
     * @param offer         the salon's offer running now or coming next (the card's badge); null if none
     */
    /**
     * @param load how busy the salon is (SalonLoads): null when it has no barber doing a service, or no working time
     *             in its booking window this week
     * @param category what kind of salon it is, as its owner said; null until he picks one
     * @param farInCity found by its name further than the near ones: the city it was looked for in ("Hyderabad"); null for
     *                  the near ones, which always come first
     * @param level     how it places itself, a brand's only once our team approved it; null for none
     * @param brandName the brand our team linked it to; null for none
     */
    public record SalonSummary(UUID id, String name, String addressLine, String area, String city, double distanceKm,
                               String photoUrl, double distanceMetres, RatingSummary rating,
                               List<PriceLine> topServices, int serviceCount, DayHours today, Boolean openNow,
                               boolean closedToday, boolean registered, OfferBadge offer, LoadView load,
                               SalonCategory category, String farInCity, SalonLevel level, String brandName) {

        public SalonSummary {
            topServices = List.copyOf(topServices);
        }

        public static SalonSummary from(ShopCard card, String photoUrl, CardFacts facts, LoadView load,
                                        String farInCity) {
            return new SalonSummary(card.id(), card.name(), card.addressLine(), card.area(), card.city(),
                    card.distanceKm() == null ? 0 : card.distanceKm(), photoUrl,
                    card.distanceMetres() == null ? 0 : card.distanceMetres(), facts.rating(), facts.topServices(),
                    facts.serviceCount(), facts.today(), facts.openNow(), facts.closedToday(), facts.registered(),
                    facts.offer(), load, card.category(), farInCity, card.level(), card.brandName());
        }
    }

    /**
     * A salon card's busy label: "Many free times · Next free 11:30 AM", "Filling fast", "Full today".
     * @param date     the day the level is about: today while it still has bookable time, else the next day the
     *                 salon works (the app then names that day: "Tomorrow: Many free times")
     * @param level    MANY (less than three quarters of that day's bookable working time taken), FILLING (three quarters or more),
     *                 FULL (no start free for even the shortest service)
     * @param nextFree the first free start from now on, within 7 days and the salon's booking window; null if none
     * @param nextFreeTime nextFree as "HH:mm" in India time (null with it)
     */
    public record LoadView(LocalDate date, String level, Instant nextFree, String nextFreeTime) {

        public static LoadView of(in.apnidukan.salon.service.SalonLoads.CardLoad load) {
            if (load == null) {
                return null;
            }
            Instant next = load.nextFree();
            return new LoadView(load.date(), load.level().name(), next, next == null ? null
                    : SalonTime.format(next.atZone(SalonTime.ZONE).toLocalTime().toSecondOfDay() / 60));
        }
    }

    /**
     * A day button's colour in "Pick a time", for the chosen services.
     * @param level MANY, FILLING or FULL as on the cards; null when the salon can't be booked that day at all (closed,
     *              nobody works, or its bookable hours are over)
     */
    public record DayBusyView(LocalDate date, String level) {

        public static DayBusyView of(in.apnidukan.salon.service.SalonLoads.DayStatus day) {
            return new DayBusyView(day.date(), day.level() == null ? null : day.level().name());
        }
    }

    /**
     * A salon card's offer: of those running today or to come (the soonest, the biggest of those starting the same day)
     * the first that is really lower; when none is, the first.
     * @param percentOff   what the owner typed; customers are told percentShown (OfferView)
     * @param from         each day from this time; null: all day (then until is null too)
     * @param lower        some service in it is really lower; false: the card shows no offer
     * @param service      the first really lower one, in the salon's order; null when none is
     * @param moreServices how many others are really lower
     */
    public record OfferBadge(int percentOff, LocalDate startsOn, LocalDate endsOn, UUID id, String from, String until,
                             Integer percentShown, boolean lower, OfferedService service, int moreServices) {

        /** @param bookable the services customers can book there, in the salon's order */
        public static OfferBadge of(SalonOffer o, List<BookedService> bookable) {
            OfferView v = OfferView.of(o, bookable);
            List<OfferPriceView> lower = v.prices().stream().filter(OfferPriceView::lower).toList();
            OfferedService first = lower.isEmpty() ? null : new OfferedService(lower.get(0).name(), lower.get(0));
            return new OfferBadge(o.percentOff(), o.startsOn(), o.endsOn(), o.id(), v.from(), v.until(),
                    v.percentShown(), v.lower(), first, Math.max(0, lower.size() - 1));
        }
    }

    /** A service named on a card with its price in the offer. */
    public record OfferedService(String name, OfferPriceView price) {
    }

    /** What a salon card shows besides the salon's own details (see SalonSummary). */
    public record CardFacts(RatingSummary rating, List<PriceLine> topServices, int serviceCount, DayHours today,
                            Boolean openNow, boolean closedToday, boolean registered, OfferBadge offer) {

        public CardFacts {
            topServices = List.copyOf(topServices);
        }
    }

    /** A service's name and price on a salon card ("from ₹150" when priceIsFrom). */
    public record PriceLine(String name, long pricePaise, boolean priceIsFrom) {
    }

    /**
     * A salon's ratings as customers see them.
     * @param count   how many customers rated it
     * @param average average stars to one decimal; null until it has 5 ratings ("New"), so one early rating can't
     *                define it
     * @param tags    what customers said went well, most mentioned first; only tags someone ticked; to customers empty
     *                until it has 5 ratings, like the average
     */
    public record RatingSummary(int count, Double average, List<TagCount> tags) {

        public RatingSummary {
            tags = List.copyOf(tags);
        }
    }

    public record TagCount(RatingTag tag, String label, int count) {
    }

    /**
     * One salon's page.
     * @param hours per weekday (1 = Monday), the salon's opening hours; a day left out is its weekly off. (A salon
     *              that hasn't set them yet: the earliest start and latest end of any barber that day)
     * @param closedDates its closed days (holidays) from today to the end of its booking window
     * @param rating      its customers' ratings
     * @param pausedUntil set while the salon has paused online bookings
     * @param photoUrl    the salon's photo, a link valid for at least 60 more minutes; null if none
     * @param maxDaysAhead how many days after today it takes online bookings (1 to 30, the owner's setting): the app
     *                     draws today plus this many day chips
     * @param offers       its offers running now or still to come, soonest first
     * @param offerMessages whether this customer gets its offer messages: null if they haven't completed a visit
     *                     there (they don't get them anyway); otherwise false once they stopped them for this salon
     * @param licensedUntil always null since December 2026 (as registered on the cards)
     * @param level         as on the card
     * @param brand         the brand our team linked it to; null for none
     * @param insidePhotoUrls its inside photos a person approved, the first 3 in the owner's order, links valid for at least 15 minutes
     * @param notTakingBookings the salon isn't taking new online bookings for now (its Clozest subscription lapsed, or it has no number customers can call);
     *                          the page says so instead of offering times. Bookings already made stay
     * @param saved             this customer saved it
     * @param messagesStopped   this customer stopped its reminders, wishes and offers (offerMessages is then false)
     * @param salonMessages     whether it can send this customer such messages: "Stop messages from this salon" shows
     *                          only when ON
     * @param registration      the one line about the business's registration, never null
     * @param phone             see publicPhone
     * @param publicPhone       the number customers can call (PublicNumberRule), 10 digits, or 11 with a 0 for a landline; null:
     *                          none. {@code phone} is the same, for older apps
     * @param priceGroup        as on the card; null for none
     * @param says              what it stands for; null: the owner didn't say
     * @param knownFor          up to three of the services customers can book there, in the owner's order
     * @param goodToKnow        what is true there, as its owner says; what isn't in it wasn't told, which is no "no"
     * @param landmark          what is near its door; null: none
     * @param people            who works there and can be booked, the oldest first (freeThatDay is null); empty for somebody
     *                          who opened very many salons today: these are people's names and faces
     * @param workPhotos        photos of its work, at most 12, checked, in the owner's order
     * @param photoSmallUrl     photoUrl's copy, 640 px wide, the whole picture; null: none (yet), use photoUrl
     * @param insidePhotoSmallUrls the same of each of insidePhotoUrls, in its order and as many; null in it: none (yet)
     * @param load              how busy it is and its next free time, exactly as on its card in the list; null: it takes no online bookings now,
     *                          or nobody there can be booked this week
     */
    public record SalonDetails(UUID id, String name, String addressLine, String area, String city, String pincode,
                               BigDecimal latitude, BigDecimal longitude, String mapLink, List<DayHours> hours,
                               Instant pausedUntil, String photoUrl, int maxDaysAhead, List<LocalDate> closedDates,
                               RatingSummary rating, List<OfferView> offers, Boolean offerMessages,
                               LocalDate licensedUntil, boolean notTakingBookings, RewardShown myReward,
                               SalonCategory category, SalonLevel level, BrandShown brand,
                               List<String> insidePhotoUrls, boolean saved, boolean messagesStopped,
                               SalonMessages salonMessages,
                               SalonRegistrationViews.RegistrationShown registration, String phone, String publicPhone, PriceGroup priceGroup,
                               Says says, List<KnownForService> knownFor, List<GoodToKnow> goodToKnow, String landmark,
                               List<BarberCard> people, List<WorkPhotoViews.WorkPhoto> workPhotos, String photoSmallUrl,
                               List<String> insidePhotoSmallUrls, LoadView load) {

        public SalonDetails {
            insidePhotoSmallUrls = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(insidePhotoSmallUrls));   // with nulls
            insidePhotoUrls = List.copyOf(insidePhotoUrls);
            knownFor = List.copyOf(knownFor);
            goodToKnow = List.copyOf(goodToKnow);
            people = List.copyOf(people);
            workPhotos = List.copyOf(workPhotos);
            hours = List.copyOf(hours);
            closedDates = List.copyOf(closedDates);
            offers = List.copyOf(offers);
        }
    }

    /** One of the two, never both: a ready line's code (the apps have the words in every language), or the owner's own words. */
    public record Says(String readyLine, String ownWords) {

        /** null for a salon that says nothing. */
        public static Says of(PublicPage p) {
            return p.readyLine() == null && p.ownWords() == null ? null : new Says(p.readyLine(), p.ownWords());
        }
    }

    public record KnownForService(UUID serviceId, String name, String icon) {
    }

    /** A salon's offers, come-back reminders and birthday wishes, for the customer who asks. */
    public enum SalonMessages {
        /** It can't send them any: they never came, or work there. Nothing to stop. */
        NONE,
        /** It can, now or later: they came, by a booking or as a walk-in with their number, and didn't stop it. */
        ON,
        /** They stopped all of them (as messagesStopped). */
        STOPPED
    }

    /** @param branches its live salons on Clozest, this one included */
    public record BrandShown(String name, String branchName, int branches) {
    }

    /** An open day: weekday 1 = Monday ... 7 = Sunday, "HH:mm" in salon time ("24:00" = midnight). */
    public record DayHours(int weekday, String open, String close) {
    }

    /**
     * A service as customers see it.
     * @param offerPricePaise its price in the salon's best offer for it that is running or still to come (only at
     *                        that offer's days and hours: the free times give each start's price); null if none
     * @param offerPrice      the same price with its lowest before the offer (null with it)
     */
    public record SalonService(UUID id, String name, int durationMinutes, long pricePaise, boolean priceIsFrom,
                               Long offerPricePaise, String icon, OfferPriceView offerPrice) {
    }

    /**
     * The barbers a customer can choose from for the chosen services.
     * @param choose  false while the salon has fewer than two barbers who can be booked: the app shows no choice; true for one
     *                alone who is a woman
     * @param barbers those who do all of the services, oldest in the salon first ("Any barber" is the app's own card)
     */
    public record BarberChoice(boolean choose, List<BarberCard> barbers) {

        public BarberChoice {
            barbers = List.copyOf(barbers);
        }
    }

    /**
     * @param photoUrl a link valid for at least 15 more minutes; null if he has no photo
     * @param bestAt   what the owner ticked for him, at most 3 active services, in the salon's order
     * @param freeThatDay whether he has any free time on the day asked; null when no day was asked
     * @param woman       the salon says she is a woman, with her yes; false says nothing
     * @param person      which person this profile is: the same id with another number is somebody else. Sent back when they are chosen
     */
    public record BarberCard(UUID id, String name, String photoUrl, List<BestAt> bestAt, Boolean freeThatDay, boolean woman, int person) {

        public BarberCard {
            bestAt = List.copyOf(bestAt);
        }
    }

    public record BestAt(UUID serviceId, String name) {
    }

    /**
     * A booking's barber: the person it was then, also when the profile is somebody else's now.
     * @param photoUrl only while the booking is ahead or in progress; null if he has none
     * @param person   as in BarberCard
     */
    public record BarberShown(UUID id, String name, String photoUrl, int person) {
    }

    /**
     * Start times for the chosen services on one date.
     * @param freeCancelMinutes a booking can be cancelled without a strike for this long after it is made (10),
     *                          whatever its start
     * @param starts exact moments; each is also given as "HH:mm" in India time
     * @param days   every day from today to the end of the salon's booking window, each with how busy it is for
     *               these services (the day buttons' colours)
     * @param reward the signed-in customer's loyalty reward earned at this salon (Pro, or within 30 days after), which
     *               their next booking uses; null when none (or when moving a booking)
     * @param loyalty the salon's loyalty rule, with this customer's count (Pooja's H2); null while the salon's
     *                loyalty isn't counting (not on Pro, also in the 30 days after Pro), or when moving a booking
     * @param offerPrices the chosen services' prices in the offers that apply at some of these starts, each with its
     *                lowest before the offer; a start's are those of its offerIds
     * @param rewardPrices the chosen services' prices with the reward, where it is paid at some of these starts
     * @param loyaltyEnded what this customer lost when loyalty ended here, for 90 days; null when nothing, or when moving
     */
    public record Slots(LocalDate date, int durationMinutes, int freeCancelMinutes, List<Slot> starts,
                        List<DayBusyView> days, RewardShown reward, LoyaltyRule loyalty,
                        List<OfferPriceView> offerPrices, List<RewardPriceView> rewardPrices,
                        LoyaltyEnded loyaltyEnded) {

        public Slots {
            rewardPrices = List.copyOf(rewardPrices);
            offerPrices = List.copyOf(offerPrices);
            starts = List.copyOf(starts);
            days = List.copyOf(days);
        }
    }

    /** A service's price with the customer's loyalty reward, and its list price. */
    public record RewardPriceView(UUID serviceId, String name, long pricePaise, long listPricePaise) {

        /** Null when this line isn't paid with a reward. */
        public static RewardPriceView of(BookedService s) {
            return "LOYALTY".equals(ServiceLine.pricedAs(s))
                    ? new RewardPriceView(s.serviceId(), s.name(), s.pricePaise(), s.listPricePaise()) : null;
        }
    }

    /**
     * A loyalty reward the customer has earned at the salon: {@code percent}% off (per service, against offers).
     * @param lastDay the last India day it can be booked with, once loyalty ended there; left out while it has none
     */
    public record RewardShown(int percent, @JsonInclude(JsonInclude.Include.NON_NULL) LocalDate lastDay) {
    }

    /**
     * Loyalty ended at the salon, for a customer who has no reward there (any more).
     * @param rewardPercent the reward they had, which ended unused; null: they only had visits counted
     * @param rewardLastDay its last India day
     */
    public record LoyaltyEnded(Integer rewardPercent, LocalDate rewardLastDay) {
    }

    /**
     * The salon's loyalty rule as the customer app words it ("Every {every}th visit: {percent}% off"), Pooja's H2.
     * @param count this customer's visits already counted since their last reward, not the next one (done visits
     *              only; as the salon's count for a number)
     * @param countedSince the India day the count started for this customer here: the later of the salon's start on
     *              Pro and their last reward (Kavya); null when visits from before that start count on
     */
    public record LoyaltyRule(int every, int percent, int count, LocalDate countedSince) {
    }

    /**
     * @param lateCancelFrom 1 hour before the start: a cancel after this moment counts as late (a strike), unless
     *                       it comes within freeCancelMinutes of booking. The confirm screen warns when it is less
     *                       than freeCancelMinutes away (the booking can be cancelled free only for those minutes)
     * @param pricePaise     what the chosen services cost at this start (with the salon's offer, if one applies)
     * @param listPricePaise their price without the offer; null when no offer applies at this start
     * @param rewardTotalPaise with the customer's reward ({@code Slots.reward}): the total the booking will cost at
     *                       this start, each service at the lower of its offer price and the reward's price (as
     *                       Loyalty prices the booking); null when there's no reward or it lowers nothing here (the
     *                       reward is then kept for a later visit)
     * @param offerIds       the offers some of the services are paid at here (Slots.offerPrices); not one whose every
     *                       service the reward makes cheaper still
     * @param rewardServiceIds the services paid with the reward here (Slots.rewardPrices): each shows the reward, never
     *                       an offer; empty without rewardTotalPaise
     * @param lowestTotalPaise the earlier total to show crossed out beside what is paid (rewardTotalPaise when set, else
     *                       pricePaise): each really lower service at its lowest before the offer, the others at what
     *                       is paid; null when none is really lower
     */
    public record Slot(Instant startAt, String time, Instant lateCancelFrom, long pricePaise, Long listPricePaise,
                       Long rewardTotalPaise, List<UUID> offerIds, List<UUID> rewardServiceIds,
                       Long lowestTotalPaise) {

        public Slot {
            offerIds = List.copyOf(offerIds);
            rewardServiceIds = List.copyOf(rewardServiceIds);
        }

        /** @param rewarded the same services with the customer's reward; null when there's none or it lowers nothing */
        public static Slot of(Instant t, Instant lateCancelFrom, List<BookedService> priced,
                              List<BookedService> rewarded) {
            List<BookedService> paid = rewarded == null ? priced : rewarded;
            long price = priced.stream().mapToLong(BookedService::pricePaise).sum();
            boolean offer = priced.stream().anyMatch(s -> s.offerId() != null);
            long list = priced.stream()
                    .mapToLong(s -> s.listPricePaise() == null ? s.pricePaise() : s.listPricePaise()).sum();
            return new Slot(t, SalonTime.format(t.atZone(SalonTime.ZONE).toLocalTime().toSecondOfDay() / 60),
                    lateCancelFrom, price, offer ? list : null,
                    rewarded == null ? null : rewarded.stream().mapToLong(BookedService::pricePaise).sum(),
                    paid.stream().map(BookedService::offerId).filter(Objects::nonNull).distinct().toList(),
                    paid.stream().map(RewardPriceView::of).filter(Objects::nonNull).map(RewardPriceView::serviceId)
                            .toList(), BookedService.lowestTotal(paid));
        }
    }

    /**
     * A booking as its customer sees it.
     * @param startCode    the 4 digits to show at the salon; only while the booking is CONFIRMED
     * @param heldUntil    the salon keeps the booking until this moment (10 minutes after the start)
     * @param canChange    true while it can still be cancelled (CONFIRMED, before the start)
     * @param canMove      true while it can also be moved to another time (the salon is approved and not paused,
     *                     and it is more than 1 hour away)
     * @param lateCancelFrom a cancel after this moment counts as late (a strike): 1 hour before the start, or 10
     *                     minutes after booking if that is later and "I can't find the salon" wasn't sent. In the past for a
     *                     booking that was moved when it was too late for that
     * @param earlierAlert true if the customer asked to be told when an earlier time opens that day
     * @param rating       the customer's rating of this visit; null if not rated
     * @param rateUntil    while set, the customer can rate the visit (or change the rating) until this moment:
     *                     completed online bookings, for 14 days after the visit; null otherwise
     * @param totalListPricePaise the total before the salon's offer or loyalty reward; null if booked without one
     * @param totalLowestPricePaise the earlier total to show crossed out (as Slot.lowestTotalPaise); null when nothing
     *                     in it is really lower than before the offer
     * @param loyaltyKept  the answer of a new booking only: the customer had an earned loyalty reward, but the offer
     *                     gave the lower price, so the reward stays for their next visit (W10); false otherwise
     * @param rewardEnds   a booking holding a loyalty reward: when that reward stops being valid (the salon left Pro:
     *                     30 days after; or it expired already), so the cancel sheet can say it won't come back;
     *                     null when no end is set (the salon on Pro) or no reward is held (Kavya)
     * @param rewardLastDay the last India day before rewardEnds, all of which the reward is good; null with it, and when
     *                      cancelling wouldn't give a reward they can use (the salon takes no bookings, theirs are paused until then)
     * @param salonPhotoUrl   the salon's photo, a link valid for at least 15 more minutes; null if none
     * @param barber          who it is with now
     * @param requestedBarber the barber the customer asked for; null for any barber. The same id as barber's with the name they chose, when
     *                        that profile is somebody else's now
     * @param barberChanged   they asked for someone, and the salon gave the booking (or that profile) to another barber: they can keep
     *                        it, move it or cancel it (a cancel is then never late: lateCancelFrom is the start). False again once
     *                        they keep it
     * @param cancelReasonCode null: cancelReason is what somebody typed, or none
     * @param publicPhone      the number to call, as on the salon's page; in GET /bookings/{id} only, null in lists
     * @param landmark         what is near its door, the same way
     * @param priceQuestion    "Did you pay more?", to ask with the rating; null: not asked (a "from" price, a walk-in, not
     *                         completed, too late to rate), and in lists
     * @param cantFind         "I can't find the salon"; null for a walk-in visit
     * @param choseWoman       this customer chose somebody told to them as a woman
     * @param salonSaysYes     the salon gave such a booking to somebody else and says the customer agreed; they haven't said "Keep it".
     *                         Also in one they then missed, which doesn't count
     * @param womanNotTold     they chose a woman, haven't answered to the person the salon changed, and it doesn't say of that one that she is a woman
     * @param unchanged        only in the answer of a move: it changed nothing (the same time and person, or the same request again)
     */
    public record BookingView(UUID id, String bookingNo, UUID salonId, String salonName, String salonAddress,
                              String mapLink, List<ServiceLine> services, long totalPricePaise,
                              Long totalListPricePaise, boolean priceIsFrom,
                              Instant startsAt, Instant endsAt, Instant heldUntil, AppointmentStatus status,
                              String startCode, String cancelReason, boolean canChange,
                              boolean canMove, Instant createdAt, Instant lateCancelFrom, boolean earlierAlert,
                              MyRating rating, Instant rateUntil, boolean loyaltyKept, Instant rewardEnds, LocalDate rewardLastDay,
                              BarberShown barber, BarberShown requestedBarber, boolean barberChanged,
                              String salonPhotoUrl, Long totalLowestPricePaise, CancelReasonCode cancelReasonCode,
                              String publicPhone, String landmark, PriceQuestion priceQuestion, CantFind cantFind, boolean choseWoman,
                              boolean salonSaysYes, boolean womanNotTold, boolean unchanged) {

        /** The answer of a move that changed nothing. */
        public BookingView nothingChanged() {
            return new BookingView(id, bookingNo, salonId, salonName, salonAddress, mapLink, services, totalPricePaise,
                    totalListPricePaise, priceIsFrom, startsAt, endsAt, heldUntil, status, startCode, cancelReason, canChange, canMove,
                    createdAt, lateCancelFrom, earlierAlert, rating, rateUntil, loyaltyKept, rewardEnds, rewardLastDay, barber, requestedBarber,
                    barberChanged, salonPhotoUrl, totalLowestPricePaise, cancelReasonCode, publicPhone, landmark,
                    priceQuestion, cantFind, choseWoman, salonSaysYes, womanNotTold, true);
        }

        /** The answer of the booking just made: the reward's percent on its lines, and whether it was kept. */
        public BookingView withLoyalty(Integer percent, boolean kept) {
            return new BookingView(id, bookingNo, salonId, salonName, salonAddress, mapLink,
                    ServiceLine.withLoyalty(services, percent), totalPricePaise, totalListPricePaise, priceIsFrom,
                    startsAt, endsAt, heldUntil, status, startCode, cancelReason, canChange, canMove, createdAt,
                    lateCancelFrom, earlierAlert, rating, rateUntil, kept, rewardEnds, rewardLastDay, barber, requestedBarber,
                    barberChanged, salonPhotoUrl, totalLowestPricePaise, cancelReasonCode, publicPhone, landmark,
                    priceQuestion, cantFind, choseWoman, salonSaysYes, womanNotTold, unchanged);
        }

        /** How to find and call the salon. */
        public BookingView withSalon(String itsPhone, String itsLandmark) {
            return new BookingView(id, bookingNo, salonId, salonName, salonAddress, mapLink, services, totalPricePaise,
                    totalListPricePaise, priceIsFrom, startsAt, endsAt, heldUntil, status, startCode, cancelReason, canChange, canMove,
                    createdAt, lateCancelFrom, earlierAlert, rating, rateUntil, loyaltyKept, rewardEnds, rewardLastDay, barber, requestedBarber,
                    barberChanged, salonPhotoUrl, totalLowestPricePaise, cancelReasonCode, itsPhone, itsLandmark,
                    priceQuestion, cantFind, choseWoman, salonSaysYes, womanNotTold, unchanged);
        }

        public BookingView withPriceQuestion(PriceQuestion q) {
            return new BookingView(id, bookingNo, salonId, salonName, salonAddress, mapLink, services, totalPricePaise,
                    totalListPricePaise, priceIsFrom, startsAt, endsAt, heldUntil, status, startCode, cancelReason, canChange, canMove,
                    createdAt, lateCancelFrom, earlierAlert, rating, rateUntil, loyaltyKept, rewardEnds, rewardLastDay, barber, requestedBarber,
                    barberChanged, salonPhotoUrl, totalLowestPricePaise, cancelReasonCode, publicPhone, landmark, q, cantFind,
                    choseWoman, salonSaysYes, womanNotTold, unchanged);
        }
    }

    /**
     * "Your booking was ₹250. Did you pay more?"
     * @param pricePaise what the booking said
     * @param answer     what they answered before; null: nothing
     */
    public record PriceQuestion(long pricePaise, PaidMore answer) {
    }

    /**
     * A customer's rating of one visit.
     * @param comment only the salon sees it; null if none
     */
    public record MyRating(int stars, List<RatingTag> tags, String comment, Instant ratedAt, Instant updatedAt) {

        public MyRating {
            tags = List.copyOf(tags);
        }
    }

    /**
     * The customer's salon preferences.
     * @param comeBackReminders "Time for your next haircut?" after a visit
     * @param salonOffers       offer messages from salons they visited (each salon can also be muted on its page)
     */
    public record SalonPreferencesView(boolean comeBackReminders, boolean salonOffers) {
    }

    /** Whether the customer gets this salon's offer messages. */
    public record OfferMessagesView(boolean on) {
    }

    // ---------- ratings on the salon's side ----------

    /**
     * A page of the salon's ratings, newest first.
     * @param summary all of the salon's ratings (with the average from the first rating on); first page only (null on
     *                later ones: keep the first page's)
     * @param next    the next page's query values (afterAt, afterId); null on the last page
     */
    public record RatingsPage(RatingSummary summary, List<SalonRating> items, RatingsNext next) {

        public RatingsPage {
            items = List.copyOf(items);
        }
    }

    /**
     * One customer's rating of a visit, as the salon sees it.
     * @param customerName who rated it ("Customer" if they have no name: never set, or the account was deleted)
     * @param comment      null if none (or the account was deleted)
     * @param visitAt      when the booking started
     */
    public record SalonRating(UUID bookingId, String bookingNo, int stars, List<RatingTag> tags, String comment,
                              List<String> services, String customerName, Instant visitAt, Instant ratedAt) {

        public SalonRating {
            tags = List.copyOf(tags);
            services = List.copyOf(services);
        }
    }

    public record RatingsNext(Instant afterAt, UUID afterId) {
    }

    /**
     * @param countedAsLate true if it was less than 1 hour before the start and more than 10 minutes after booking
     *                      (a strike)
     */
    public record CancelResult(BookingView booking, boolean countedAsLate) {
    }

    // ---------- salon side ----------

    /**
     * An appointment on the salon's screens. Never carries the customer's start code.
     * @param customerName the customer's name (or "Customer" if they haven't set one); bookings only
     * @param customerPhone the customer's phone, to call someone running late; bookings, and a number given on the phone; only for the owner and
     *                      helpers (null for barbers), and only while the booking is ahead or in progress (null once
     *                      it is completed, cancelled or missed)
     * @param notStarted   true if it is CONFIRMED and its start has passed: the screen shows "not started" so staff
     *                     press Start or No-show
     * @param noShowFrom   bookings and walk-ins: No-show is allowed from this moment
     * @param addedByMe    whether the person asking added it (a barber may remove only the breaks he added)
     * @param whatsAppReminderAt a walk-in kept for later (Grow): when its WhatsApp reminder is due to go (W07's line);
     *                     null when none is waiting
     * @param loyaltyKept  the answer of a walk-in just added only: the number had an earned loyalty reward, but the
     *                     offer gave the lower price, so the reward stays for the next visit (W10); false otherwise
     * @param requestedStaffId the barber the customer asked for ("Requested"), also after the booking was given to
     *                     someone else; null for any barber, walk-ins and blocks
     * @param requestedStaffName his name
     * @param cancelReasonCode a booking that was missed, and the salon took that back: how ({@link CancelReasonCode}); null
     *                     for anything else
     * @param lateBookingId a walk-in added from a missed booking (WalkIn.lateBookingId) that no longer counts as missed: that
     *                     booking; null for anything else
     * @param byPhone      a walk-in written down for somebody who phoned
     * @param choseWoman   the customer chose somebody told to them as a woman: to give it to anybody who isn't, they are asked first
     */
    public record AppointmentView(UUID id, AppointmentKind kind, BlockType blockType, UUID staffId,
                                  AppointmentStatus status, Instant startsAt, Instant endsAt, Instant startedAt,
                                  Boolean startedWithCode, List<ServiceLine> services, String bookingNo,
                                  String customerName, String customerPhone, String guestName,
                                  String cancelReason, UUID closureId, boolean notStarted, Instant noShowFrom,
                                  boolean addedByMe, Instant whatsAppReminderAt, boolean loyaltyKept,
                                  UUID requestedStaffId, String requestedStaffName,
                                  CancelReasonCode cancelReasonCode, UUID lateBookingId, boolean choseWoman, boolean byPhone) {

        /** The answer of the walk-in just added: the reward's percent on its lines, and whether it was kept. */
        public AppointmentView withLoyalty(Integer percent, boolean kept) {
            return new AppointmentView(id, kind, blockType, staffId, status, startsAt, endsAt, startedAt,
                    startedWithCode, ServiceLine.withLoyalty(services, percent), bookingNo, customerName,
                    customerPhone, guestName, cancelReason, closureId, notStarted, noShowFrom, addedByMe,
                    whatsAppReminderAt, kept, requestedStaffId, requestedStaffName, cancelReasonCode, lateBookingId,
                    choseWoman, byPhone);
        }

        /** With the name of the barber the customer asked for. */
        public AppointmentView withRequestedName(String name) {
            return new AppointmentView(id, kind, blockType, staffId, status, startsAt, endsAt, startedAt,
                    startedWithCode, services, bookingNo, customerName, customerPhone, guestName, cancelReason,
                    closureId, notStarted, noShowFrom, addedByMe, whatsAppReminderAt, loyaltyKept, requestedStaffId,
                    name, cancelReasonCode, lateBookingId, choseWoman, byPhone);
        }

        /** With the reason's code. */
        public AppointmentView withCancelCode(CancelReasonCode code) {
            return new AppointmentView(id, kind, blockType, staffId, status, startsAt, endsAt, startedAt,
                    startedWithCode, services, bookingNo, customerName, customerPhone, guestName, cancelReason,
                    closureId, notStarted, noShowFrom, addedByMe, whatsAppReminderAt, loyaltyKept, requestedStaffId,
                    requestedStaffName, code, lateBookingId, choseWoman, byPhone);
        }

        public static AppointmentView of(Appointment a, List<BookedService> services, String customerName,
                                         String customerPhone, Instant now, Instant noShowFrom, UUID viewer) {
            return of(a, services, customerName, customerPhone, now, noShowFrom, viewer, null);
        }

        public static AppointmentView of(Appointment a, List<BookedService> services, String customerName,
                                         String customerPhone, Instant now, Instant noShowFrom, UUID viewer,
                                         Instant whatsAppReminderAt) {
            boolean notStarted = a.status() == AppointmentStatus.CONFIRMED && !now.isBefore(a.startsAt());
            return new AppointmentView(a.id(), a.kind(), a.blockType(), a.staffId(), a.status(), a.startsAt(),
                    a.endsAt(), a.startedAt(), a.startedWithCode(), ServiceLine.from(services), a.bookingNo(),
                    customerName, customerPhone, a.guestName(), a.cancelReason(), a.closureId(),
                    notStarted, a.kind() == AppointmentKind.BLOCK ? null : noShowFrom,
                    viewer != null && viewer.equals(a.createdBy()), whatsAppReminderAt, false,
                    a.askedName() == null ? a.requestedStaffId() : null, null, null, a.lateBookingId(), a.womanChosen(),
                    a.byPhone());
        }
    }

    /**
     * The owner's look back over a range of days, one page at a time.
     * @param counts            how many appointments ended in each status (COMPLETED, NO_SHOW, ...), whole range;
     *                          on the first page only (null on later pages: the app keeps the first page's)
     * @param completedPaise    the booked prices of everything COMPLETED (what each was booked at, offer applied; "from" prices count at their base), whole range;
     *                          first page only, like counts
     * @param appointments      bookings and walk-ins in the range, latest first, at most 100 on this page
     * @param truncated         true when there is another page (same as next != null; kept for apps that show a
     *                          "pick fewer days" note instead of loading more)
     * @param next              the next page's afterStart and afterId; null on the last page
     */
    public record HistoryView(LocalDate from, LocalDate to, Map<String, Long> counts, Long completedPaise,
                              List<AppointmentView> appointments, boolean truncated, AppointmentCursor next) {
    }

    /**
     * The day screen: one column per barber, or (GET /salon/day?since=) only what changed since an earlier answer.
     * @param barbers      the whole day (full answers); null in a delta
     * @param myStaffId    the caller's own barber profile (a barber), so the app knows which column is his; else null
     * @param full         true: barbers is the whole day (replace what the app holds); false: a delta
     * @param seq          send this back as since= to get only what changed after this answer (opaque)
     * @param setupVersion the salon's setup this answer was made under (for information: a change makes the next
     *                     delta a full answer by itself)
     * @param changed      a delta's appointments that are new or changed on this board, in the order they were
     *                     written: replace by id (or add to the barber's column by staffId); null in full answers
     * @param removed      a delta's appointment ids that are no longer on this board (moved to another day or barber,
     *                     a removed block): drop them if shown; null in full answers
     * @param mayAddWalkIns whether the caller may add walk-ins: the owner, and those he gave it to
     * @param cantFind     customers who can't find the salon, all of them, the first sent first (none on another day than today);
     *                     null: as in the answer before (a delta in which nothing changed)
     */
    public record DayView(LocalDate date, List<BarberColumn> barbers, UUID myStaffId, boolean full, String seq,
                          long setupVersion, List<AppointmentView> changed, List<UUID> removed, boolean mayAddWalkIns,
                          List<CantFindCard> cantFind) {
    }

    /**
     * The upcoming list's delta (GET /salon/upcoming?since=).
     * @param full    true: load the pages again (GET /salon/upcoming), then go on with seq
     * @param changed bookings new or changed on the list, in the order they were written (null when full)
     * @param removed ids no longer on the list (null when full)
     */
    public record UpcomingChanges(boolean full, String seq, long setupVersion, List<AppointmentView> changed,
                                  List<UUID> removed) {
    }

    /**
     * @param hours his working hours that day, "HH:mm" in India time
     * @param woman customers see "Woman" under this name now
     */
    public record BarberColumn(UUID staffId, String name, List<HoursBlock> hours, List<AppointmentView> appointments, boolean woman) {
    }

    public record HoursBlock(String start, String end) {
    }

    /** The free times of one day for a booking by phone. @param lastDate the last day there is: as online */
    public record PhoneTimes(LocalDate date, LocalDate lastDate, List<PersonTimes> people) {
        public PhoneTimes {
            people = List.copyOf(people);
        }
    }

    /** @param starts quarter hours; empty: no free time that day */
    public record PersonTimes(UUID staffId, String name, List<Instant> starts) {
        public PersonTimes {
            starts = List.copyOf(starts);
        }
    }

    /**
     * What a service costs for a walk-in starting now: {@code pricePaise} is what the customer pays (the salon's offer
     * price when one applies now, as for a booking starting now; with the number's loyalty reward, the lower of the
     * two), {@code listPricePaise} its own price when an offer or the reward applies (null otherwise; never shown crossed
     * out for an OFFER: the lowest price of the 30 days before isn't here), and
     * {@code offerUntil} the India time today the offer's hours end ("14:00"; null when no offer applies or it runs
     * all day). {@code pricedAs}: OFFER, LOYALTY or LIST (as the walk-in's service lines).
     */
    public record WalkInPrice(UUID serviceId, long pricePaise, boolean priceIsFrom, Long listPricePaise,
                              String offerUntil, String pricedAs) {
    }

    /**
     * Every service's price for a walk-in with this number (POST /salon/walk-ins/prices): each service the lower of
     * the offer and the number's earned loyalty reward (Pro, or within 30 days after Pro).
     * @param reward the earned reward this visit uses on every service it makes cheaper; null when there is none
     * @param loyaltyCounts a visit with a number counts for loyalty now (on Pro, and not switched off)
     */
    public record WalkInPrices(List<WalkInPrice> prices, RewardPercent reward, boolean loyaltyCounts) {

        public WalkInPrices {
            prices = List.copyOf(prices);
        }
    }

    /** A loyalty reward's percent. */
    public record RewardPercent(int percent) {
    }

    /**
     * A walk-in suggestion for one barber.
     * @param freeNow true if he can start now
     * @param startAt now, or his earliest later start today; null if he can't fit it in today
     */
    public record WalkInOption(UUID staffId, String name, boolean freeNow, Instant startAt, String time,
                               long bookedMinutesToday) {
    }

    /**
     * Someone in the salon, for the owner's walk-in access screen.
     * @param staffId his barber row if he is a barber with a sign-in
     */
    public record MemberView(UUID userId, String name, String phone, String role, UUID staffId,
                             boolean walkInAccess) {
    }

    public record PauseView(Instant pausedUntil) {
    }

    /** A closed day: one block per barber, all sharing closureId. */
    public record ClosureView(UUID closureId, LocalDate date, int barbers) {
    }
}

package in.apnidukan.salon.api;

import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.salon.api.SalonOfferResponses.OfferPriceView;
import in.apnidukan.salon.domain.CardLine;
import in.apnidukan.salon.domain.RegistrationKind;
import in.apnidukan.salon.domain.SocialLink;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What the salon web page shows of one salon. Anybody with the link reads it: only what the salon tells everyone. Never the
 * people who work there, a phone number, how full it is or anything about a customer. Dates are India dates, "HH:mm" India
 * time ("24:00": midnight).
 */
public final class SalonWebPageViews {

    private SalonWebPageViews() {
    }

    /**
     * @param category          null until its owner chose one
     * @param takingBookings    false: no new bookings now, so {@code day} is null
     * @param pausedUntil       when the owner's pause ends; null: not paused, or no end is known
     * @param mapLink           directions to it
     * @param services          those customers can book, in the salon's order
     * @param registration      which paper the business has, never null
     * @param frontPhotoUrl     its front photo, a link that doesn't run out; null: none (yet). A photo the owner said was made
     *                          with AI is in none of these three: then the next one is here
     * @param insidePhotoUrls   as frontPhotoUrl, at most 6, in order
     * @param previewPhotoUrl   the picture for a link's preview; null: none may be used
     * @param card              the salon's own card for the next visit, while it goes with its reminders; null: none
     * @param link              the salon's video or page, with that card; null: none
     * @param shopNumber        for the Play Store link only
     * @param day               only when a day was asked for
     * @param keepSeconds       how long this answer may be kept
     */
    public record WebPage(UUID id, String name, String area, String city, SalonCategory category, WebRating rating,
                          WebHours hours, boolean takingBookings, Instant pausedUntil, String mapLink,
                          List<WebService> services, WebRegistration registration, String frontPhotoUrl,
                          List<String> insidePhotoUrls, String previewPhotoUrl, WebCard card, SocialLink link,
                          long shopNumber, WebDay day, long keepSeconds) {

        public WebPage {
            services = List.copyOf(services);
            insidePhotoUrls = List.copyOf(insidePhotoUrls);
        }

        public WebPage with(WebDay asked, long seconds) {
            return new WebPage(id, name, area, city, category, rating, hours, takingBookings, pausedUntil, mapLink, services,
                    registration, frontPhotoUrl, insidePhotoUrls, previewPhotoUrl, card, link, shopNumber, asked, seconds);
        }
    }

    /**
     * Only which paper, never the number: anybody can read this page, and an owner's GST number holds his PAN. The app
     * shows it, where people book.
     */
    public record WebRegistration(RegistrationKind.Shown paper) {
    }

    /**
     * What the page needs to draw the card, as MessageCards.MessageCard.
     * @param design     the drawing's number
     * @param line       a ready line's code; null with words, or for none
     * @param services   the names in the line SERVICES
     * @param photoUrl   a link that doesn't run out, as frontPhotoUrl; null: draw it without a photo
     * @param madeWithAi the photo must say "Made with AI"
     */
    public record WebCard(int design, CardLine line, String words, List<String> services, String photoUrl,
                          boolean madeWithAi) {

        public WebCard {
            services = List.copyOf(services);
        }
    }

    /**
     * @param average    to one decimal; null below 5 ratings
     * @param count      0: none yet; null below 5
     * @param fewerThan5 1 to 4 ratings
     */
    public record WebRating(Double average, Integer count, boolean fewerThan5) {
    }

    /**
     * @param openNow     null: it hasn't told its hours
     * @param openUntil   while it is open
     * @param opensAt     while it is closed and opens later today
     * @param closedToday its weekly off, a holiday, or nobody works today
     */
    public record WebHours(Boolean openNow, String openUntil, String opensAt, boolean closedToday) {
    }

    /**
     * @param pricePaise its usual price
     * @param offer      a price in an offer that is really lower than its lowest before; null: none (never say "offer" then)
     */
    public record WebService(UUID id, String name, String icon, int durationMinutes, long pricePaise, boolean priceIsFrom,
                             WebOffer offer) {
    }

    /**
     * @param price  with the lowest price before the offer, which must stand beside it
     * @param from   each day from this time; null: all day (then until is null too)
     */
    public record WebOffer(OfferPriceView price, LocalDate startsOn, LocalDate endsOn, String from, String until) {
    }

    public enum DayState {
        /** {@code free} is of the day asked for. */
        FREE,
        FULL,
        /** Closed that day, or nobody works. */
        CLOSED,
        /** The day, or its last hour that could be booked, is past. */
        OVER,
        /** Further ahead than the salon takes bookings. */
        NOT_YET
    }

    /**
     * @param asked the day asked for
     * @param free  that day's free times, else those of the first day that has any, today included; null: none in the
     *              next 14 days
     */
    public record WebDay(LocalDate asked, DayState state, WebFree free) {
    }

    /**
     * @param service the one the times are for; its offer: the one some of that day's free times are in
     * @param times   1 to 3 of the free ones, the first first. Never how many there are
     */
    public record WebFree(LocalDate date, WebService service, List<WebTime> times) {

        public WebFree {
            times = List.copyOf(times);
        }
    }

    /** @param pricePaise what the service costs at that time */
    public record WebTime(Instant startAt, String time, long pricePaise) {
    }
}

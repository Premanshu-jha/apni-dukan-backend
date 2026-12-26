package in.apnidukan.salon.api;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.salon.api.BookingResponses.BrandShown;
import in.apnidukan.salon.api.BookingResponses.KnownForService;
import in.apnidukan.salon.api.BookingResponses.Says;
import in.apnidukan.salon.api.SalonOfferResponses.OfferPriceView;
import in.apnidukan.salon.domain.CardLine;
import in.apnidukan.salon.domain.GoodToKnow;
import in.apnidukan.salon.domain.RatingTag;
import in.apnidukan.salon.domain.RegistrationKind;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What the salon web page shows of one salon. Anybody with the link reads it: only what the salon tells everyone. Never the
 * people who work there, what one of them is best at or that one is a woman, how full a day is or anything about a customer. A phone
 * number only when its owner chose it for everybody. Dates are India dates, "HH:mm" India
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
     * @param insidePhotoUrls   as frontPhotoUrl, at most 3, in order
     * @param previewPhotoUrl   the picture for a link's preview; null: none may be used
     * @param card              the salon's own card for the next visit, while it goes with its reminders; null: none
     * @param link              always null: the website of before V308 reads it
     * @param shopNumber        for the Play Store link only
     * @param day               only when a day or a service was asked for
     * @param keepSeconds       how long this answer may be kept
     * @param address           as the app shows it. This one, level, brand, praise and holidays are null until its owner agreed to the
     *                          policy that names them (SalonPageConsent)
     * @param level             null: none, or its owner agreed to the policy that has price groups instead (profile)
     * @param brand             null: none
     * @param praise            what customers ticked, most first; empty below 5 ratings: one person's word would show
     * @param week              Monday to Sunday; empty: it has no hours
     * @param holidays          whole days it is closed, from today to bookableUntil
     * @param today             the day in India this answer is of
     * @param bookableUntil     the last day it takes bookings for
     * @param timesBusy         free times were asked for, but too many are at this moment: day is null, the rest is right. Try
     *                          again in a few seconds
     * @param profile           null until its owner agreed to the policy that says anybody can read it (PublicNumberConsent)
     */
    public record WebPage(UUID id, String name, String area, String city, SalonCategory category, WebRating rating,
                          WebHours hours, boolean takingBookings, Instant pausedUntil, String mapLink,
                          List<WebService> services, WebRegistration registration, String frontPhotoUrl,
                          List<String> insidePhotoUrls, String previewPhotoUrl, WebCard card, String link,
                          long shopNumber, WebDay day, long keepSeconds, WebAddress address, SalonLevel level,
                          BrandShown brand, List<WebPraise> praise, List<WebWeekday> week, List<LocalDate> holidays,
                          LocalDate today, LocalDate bookableUntil, boolean timesBusy, WebProfile profile) {

        public WebPage {
            services = List.copyOf(services);
            insidePhotoUrls = List.copyOf(insidePhotoUrls);
            praise = praise == null ? null : List.copyOf(praise);
            week = List.copyOf(week);
            holidays = holidays == null ? null : List.copyOf(holidays);
        }

        public WebPage with(WebDay asked, long seconds) {
            return new WebPage(id, name, area, city, category, rating, hours, takingBookings, pausedUntil, mapLink, services,
                    registration, frontPhotoUrl, insidePhotoUrls, previewPhotoUrl, card, link, shopNumber, asked, seconds,
                    address, level, brand, praise, week, holidays, today, bookableUntil, false, profile);
        }

        public WebPage withoutTimes(long seconds) {
            return new WebPage(id, name, area, city, category, rating, hours, takingBookings, pausedUntil, mapLink, services,
                    registration, frontPhotoUrl, insidePhotoUrls, previewPhotoUrl, card, link, shopNumber, null, seconds,
                    address, level, brand, praise, week, holidays, today, bookableUntil, true, profile);
        }
    }

    /**
     * What the salon says of itself, as on its page in the app.
     * @param says        null: nothing
     * @param knownFor    at most 3 of its services, in its order
     * @param goodToKnow  WOMEN_STAFF says that a woman works there, never who
     * @param workPhotos  in its order, at most 12, with links that don't run out; one whose copy isn't up yet is left out
     * @param publicPhone the number its owner chose for everybody, as it is dialled; null: none
     * @param landmark    what is near its door; null: none
     */
    public record WebProfile(Says says, List<KnownForService> knownFor, List<GoodToKnow> goodToKnow, List<WebWorkPhoto> workPhotos,
                             String publicPhone, String landmark, PriceGroup priceGroup) {

        public WebProfile {
            knownFor = List.copyOf(knownFor);
            goodToKnow = List.copyOf(goodToKnow);
            workPhotos = List.copyOf(workPhotos);
        }
    }

    public record WebWorkPhoto(UUID id, String url, String serviceName) {
    }

    /** @param line null: there is a phone number in it */
    public record WebAddress(String line, String area, String city, String pincode) {
    }

    /** @param count how many customers ticked it */
    public record WebPraise(RatingTag tag, int count) {
    }

    /**
     * @param day  1: Monday
     * @param open null, as close: closed that weekday
     */
    public record WebWeekday(int day, String open, String close) {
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
     * @param days  today and the days after, as far as it takes bookings, at most 14: for the same service
     */
    public record WebDay(LocalDate asked, DayState state, WebFree free, List<WebDate> days) {

        public WebDay {
            days = List.copyOf(days);
        }
    }

    /** @param state never NOT_YET */
    public record WebDate(LocalDate date, DayState state) {
    }

    /**
     * @param service the one the times are for; its offer: the one some of that day's free times are in
     * @param times   1 to 3 of the free ones, as far apart as the service takes, the first first
     * @param starts  every start of that day, as the app offers them: one a quarter of an hour, so 96 at most
     */
    public record WebFree(LocalDate date, WebService service, List<WebTime> times, List<WebTime> starts) {

        public WebFree {
            starts = List.copyOf(starts);
            times = List.copyOf(times);
        }
    }

    /** @param pricePaise what the service costs at that time */
    public record WebTime(Instant startAt, String time, long pricePaise) {
    }
}

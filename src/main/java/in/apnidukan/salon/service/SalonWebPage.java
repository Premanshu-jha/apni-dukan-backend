package in.apnidukan.salon.service;

import com.github.benmanes.caffeine.cache.Caffeine;
import in.apnidukan.common.context.SalonLinks;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.SalonWebPageViews.WebDay;
import in.apnidukan.salon.api.SalonWebPageViews.WebPage;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.service.SalonWebPageReads.Facts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The salon web page's data, for our website's server ({@link WebPageDoor}). A link shared in a big WhatsApp group must not
 * be felt by anyone booking:
 * <ul>
 *   <li>each server keeps a salon's answer for 30 seconds, and of many asking at once one reads it (OneLoad); a link to a
 *       salon that isn't there is kept as well;</li>
 *   <li>what is kept can't be multiplied by making up links: a past day is one entry whatever its date, so is a far one, and
 *       an unknown service is the first one;</li>
 *   <li>the live salons' ids and codes are known here, read once a minute: a made-up link is told from a real one without
 *       looking it up, and only so many unknown ones a minute are looked up at all (a salon approved this very minute);</li>
 *   <li>only what is worked out counts for the limits of all visitors together, never an answer we still have. Pages and
 *       days have a limit each, and a salon's days one of their own, so people looking through one salon's days never take
 *       another's page, nor its services and prices;</li>
 *   <li>only a few are worked out at once ({@code reads-at-once}), days leaving one place for pages; one more waits a
 *       moment, then it is 503 SERVICE_BUSY. So the page holds at most that many of the database connections.</li>
 * </ul>
 * A day over a limit isn't an error: the page comes without it ({@code timesBusy}).
 * The website keeps an answer {@code keepSeconds}: 5 minutes, one with free times 1 minute, less when the salon opens,
 * closes or ends its pause before.
 */
@Service
public class SalonWebPage {

    private static final Logger log = LoggerFactory.getLogger(SalonWebPage.class);
    static final Duration KEPT = Duration.ofSeconds(30);
    static final long KEEP_PAGE = 300;
    static final long KEEP_TIMES = 60;
    static final long KEEP_LEAST = 5;
    static final Duration WAIT = Duration.ofMillis(300);
    /** Stand for every past day, and for every day past the furthest. */
    private static final LocalDate PAST = LocalDate.of(2000, 1, 1);
    private static final LocalDate FAR = LocalDate.of(9999, 1, 1);
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern ID = Pattern.compile("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern CODE = Pattern.compile("[2-9a-z]{7}");
    private static final int SALONS_KEPT = 5_000;
    /** Free times kept in all days together, about 120 bytes each. */
    private static final long TIMES_KEPT = 300_000;

    private static final Duration LIVE_KEPT = Duration.ofMinutes(1);
    private static final String LIVE = "live";

    /** @param ids the codes' values, for looking up */
    private record Live(Map<String, UUID> codes, Set<UUID> ids) {
        static final Live NONE = new Live(Map.of(), Set.of());
    }

    private record DayKey(UUID salonId, LocalDate date, UUID serviceId) {
    }

    private final WebPageDoor door;
    private final SalonWebPageReads reads;
    private final Clock clock;
    /** Package-private for the test, which takes every place to see the busy answer. */
    final Semaphore places;
    /** Taken by a day before its place: one fewer, so that a page always finds one. */
    private final Semaphore dayPlaces;
    private final SalonLinks links;
    private final OneLoad<String, Optional<UUID>> codes;
    private final OneLoad<UUID, Optional<Facts>> pages;
    private final OneLoad<DayKey, Optional<WebDay>> days;
    private final OneLoad<String, Live> live;
    /** Should they not be read: as they were. */
    private volatile Live lastLive = Live.NONE;

    public SalonWebPage(WebPageDoor door, SalonWebPageReads reads, SalonLinks links, Clock clock,
                        @Value("${app.salon.web-page.reads-at-once:3}") int readsAtOnce) {
        this.door = door;
        this.reads = reads;
        this.clock = clock;
        this.places = new Semaphore(Math.max(1, readsAtOnce), true);
        this.dayPlaces = new Semaphore(Math.max(1, readsAtOnce - 1), true);
        this.links = links;
        this.codes = new OneLoad<>(Caffeine.newBuilder().maximumSize(SALONS_KEPT).expireAfterWrite(KEPT)
                .ticker(this::nanos).build());
        this.pages = new OneLoad<>(Caffeine.newBuilder().maximumSize(SALONS_KEPT).expireAfterWrite(KEPT)
                .ticker(this::nanos).build());
        this.live = new OneLoad<>(Caffeine.newBuilder().maximumSize(1).expireAfterWrite(LIVE_KEPT)
                .ticker(this::nanos).build());
        this.days = new OneLoad<>(Caffeine.newBuilder().maximumWeight(TIMES_KEPT)
                .weigher((DayKey k, Optional<WebDay> d) -> weight(d)).expireAfterWrite(KEPT)
                .ticker(this::nanos).build());
    }

    /**
     * @param secret  what the website's server sent (WebPageDoor)
     * @param salon   the salon's id, or its short link's code; anything else is no salon
     * @param day     "yyyy-MM-dd", or null: today with a service, no free times without
     * @param service the service the free times are for; null, or one that isn't there: the first
     * @throws ApiException 404 SALON_NOT_FOUND; 400 VALIDATION_FAILED for a day or service that isn't one; WebPageDoor's
     */
    public WebPage page(String secret, String salon, String day, String service) {
        door.check(secret);
        LocalDate given = date(day);
        UUID named = id(service);
        Live known = live.get(LIVE, this::readLive);
        UUID salonId = salonId(salon, known).orElseThrow(SalonWebPage::gone);
        boolean isLive = known.ids().contains(salonId);
        Instant now = clock.instant();
        // Not one from before it opened or closed, or from yesterday, though it is kept
        Facts facts = pages.get(salonId, f -> f.isEmpty() || now.isBefore(f.get().changesAt()), () -> page(salonId, isLive))
                .orElseThrow(SalonWebPage::gone);
        WebPage page = facts.page();
        long left = Math.max(KEEP_LEAST, Duration.between(now, facts.changesAt()).toSeconds());
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        LocalDate asked = given == null && named != null ? today : given;
        if (asked == null || !page.takingBookings() || page.services().isEmpty()) {
            return page.with(null, Math.min(KEEP_PAGE, left));
        }
        UUID forService = page.services().stream().anyMatch(s -> s.id().equals(named)) ? named
                : page.services().get(0).id();
        DayKey key = new DayKey(salonId, kept(asked, today, page.bookableUntil()), forService);
        WebDay found;
        try {
            found = days.get(key, () -> day(key)).orElse(null);
        } catch (Busy tooMany) {
            return page.withoutTimes(KEEP_LEAST);
        }
        return page.with(found == null ? null : new WebDay(asked, found.state(), found.free(), found.days()),
                Math.min(KEEP_TIMES, left));
    }

    private Optional<Facts> page(UUID salonId, boolean isLive) {
        if (!isLive) {
            door.countUnknown();
        }
        return placed(places, () -> {
            if (isLive) {
                door.count();   // once it has its place: one refused for that costs nobody anything
            }
            return reads.facts(salonId);
        });
    }

    private Optional<WebDay> day(DayKey key) {
        try {
            return placed(dayPlaces, () -> placed(places, () -> {
                door.countDay(key.salonId());
                return reads.day(key.salonId(), key.date(), key.serviceId());
            }));
        } catch (ApiException limit) {
            if (limit.getStatus() == HttpStatus.TOO_MANY_REQUESTS || limit.getStatus() == HttpStatus.SERVICE_UNAVAILABLE) {
                throw new Busy(limit);
            }
            throw limit;
        }
    }

    /** The free times are over a limit. */
    private static final class Busy extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Busy(ApiException limit) {
            super("free times over a limit", limit, false, false);
        }
    }

    private static int weight(Optional<WebDay> day) {
        return 10 + day.map(WebDay::free).map(f -> f.starts() == null ? f.times().size() : f.starts().size()).orElse(0);
    }

    /** An unknown id gives itself: whether it is one is found out when its page is worked out. */
    private Optional<UUID> salonId(String salon, Live known) {
        if (ID.matcher(salon).matches()) {
            return Optional.of(UUID.fromString(salon));
        }
        String code = salon.toLowerCase(Locale.ROOT);   // typed from a poster, perhaps in capitals
        if (!CODE.matcher(code).matches()) {
            return Optional.empty();
        }
        UUID id = known.codes().get(code);
        return id != null ? Optional.of(id) : codes.get(code, () -> {
            door.countUnknown();
            return placed(places, () -> links.find(code));
        });
    }

    private Live readLive() {
        try {
            Map<String, UUID> codesNow = links.live();
            lastLive = new Live(Map.copyOf(codesNow), Set.copyOf(codesNow.values()));
        } catch (DataAccessException | TransactionException e) {   // the second: no connection to be had
            log.warn("The live salons couldn't be read ({}); going on with the last ones", e.getClass().getSimpleName());
        }
        return lastLive;
    }

    private static ApiException gone() {
        return new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon.");
    }

    /** @param last the last day this salon takes bookings for */
    static LocalDate kept(LocalDate asked, LocalDate today, LocalDate last) {
        return asked.isBefore(today) ? PAST : asked.isAfter(last) ? FAR : asked;
    }

    private static <T> T placed(Semaphore places, Supplier<T> read) {
        if (!inTime(places)) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                    "We're having a short problem. Try again in a few seconds.").retryAfter(2);
        }
        try {
            return read.get();
        } finally {
            places.release();
        }
    }

    /** The next place is free within milliseconds as a rule: a short wait instead of a first visitor's page refused. */
    private static boolean inTime(Semaphore places) {
        try {
            return places.tryAcquire(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static LocalDate date(String day) {
        if (day == null) {
            return null;
        }
        try {
            if (DATE.matcher(day).matches()) {
                return LocalDate.parse(day);
            }
        } catch (DateTimeException notADay) {
            // 2026-02-30: refused as any other text
        }
        throw SalonCalendar.invalid("day", "must be a day like 2026-12-29");
    }

    private static UUID id(String service) {
        if (service == null) {
            return null;
        }
        if (!ID.matcher(service).matches()) {
            throw SalonCalendar.invalid("service", "must be a service's id");
        }
        return UUID.fromString(service);
    }

    private long nanos() {
        return TimeUnit.MILLISECONDS.toNanos(clock.millis());
    }
}

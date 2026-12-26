package in.apnidukan.salon.service;

import in.apnidukan.common.context.ReviewAccounts;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.DirectionsViews.GoogleYes;
import in.apnidukan.salon.api.DirectionsViews.Mode;
import in.apnidukan.salon.api.DirectionsViews.Way;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.DirectionsYesStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * The way from a customer to a salon, asked of Google by us, so that the key never leaves the server: on foot under a kilometre, else by
 * two-wheeler. Where they are and the way itself are only passed on: not stored, not kept for the next one who asks, in no log.
 *
 * <p>Google asks money past a free amount each month, so before it is asked, in this order: the customer's yes; everybody's count of
 * the day for that kind of way (Google's day, which starts at midnight Pacific time), half of which is kept for people who have a booking
 * at that salon today, so a few accounts can't take the way from who must find it now; this person's, {@value #PER_DAY} a day; and at most {@value #AT_ONCE} questions at once on one server, so a slow Google holds no more threads than
 * that. The counts are in Redis, for all servers; while it is down nobody is asked for (503 SERVICE_BUSY). No database
 * transaction is open while Google is asked.
 */
@Service
public class Directions {

    static final int WALK_UNDER_METRES = 1_000;
    /** Further than anybody goes to a salon. */
    static final int FURTHEST_METRES = 100_000;
    static final int PER_DAY = 10;
    static final int AT_ONCE = 20;
    private static final ZoneId GOOGLE_ZONE = ZoneId.of("America/Los_Angeles");
    private static final int AHEAD = 50;
    private static final Logger log = LoggerFactory.getLogger(Directions.class);

    private final GoogleRoutes google;
    private final int walksPerDay;
    private final int twoWheelersPerDay;
    private final DirectionsYesStore yes;
    private final ShopDirectory shops;
    private final ReviewAccounts reviewAccounts;
    private final AppointmentStore appointments;
    private final UserDirectory users;
    private final RateLimiter limits;
    private final Clock clock;
    private final Semaphore places = new Semaphore(AT_ONCE);

    @Autowired
    public Directions(@Value("${app.directions.google-key:}") String key, @Value("${app.directions.google-url:}") String url,
                      @Value("${app.directions.walks-per-day}") int walksPerDay,
                      @Value("${app.directions.two-wheelers-per-day}") int twoWheelersPerDay, DirectionsYesStore yes, ShopDirectory shops,
                      ReviewAccounts reviewAccounts, AppointmentStore appointments, UserDirectory users, RateLimiter limits, Clock clock) {
        this(key.isBlank() ? null : new GoogleRoutes(key.strip(), url.isBlank() ? GoogleRoutes.GOOGLE : URI.create(url.strip())),
                walksPerDay, twoWheelersPerDay, yes, shops, reviewAccounts, appointments, users, limits, clock);
    }

    /** @param google null: off */
    Directions(GoogleRoutes google, int walksPerDay, int twoWheelersPerDay, DirectionsYesStore yes, ShopDirectory shops,
               ReviewAccounts reviewAccounts, AppointmentStore appointments, UserDirectory users, RateLimiter limits, Clock clock) {
        this.google = google;
        this.walksPerDay = walksPerDay;
        this.twoWheelersPerDay = twoWheelersPerDay;
        this.yes = yes;
        this.shops = shops;
        this.reviewAccounts = reviewAccounts;
        this.appointments = appointments;
        this.users = users;
        this.limits = limits;
        this.clock = clock;
    }

    public GoogleYes mine(UUID userId) {
        return yes.since(userId).map(t -> new GoogleYes(true, t)).orElse(new GoogleYes(false, null));
    }

    @Transactional
    public GoogleYes set(UUID userId, boolean allowed) {
        if (!allowed) {
            yes.forget(userId);
            return new GoogleYes(false, null);
        }
        if (!users.lockIfActive(userId)) {   // an account being deleted at this moment keeps nothing
            throw new ApiException(HttpStatus.UNAUTHORIZED, "NOT_SIGNED_IN", "Sign in first.");
        }
        yes.yes(userId, clock.instant().truncatedTo(ChronoUnit.MICROS));
        return mine(userId);
    }

    /** See DirectionsController for the errors. */
    public Way way(UUID userId, BigDecimal fromLat, BigDecimal fromLng, UUID salonId) {
        if (google == null) {
            throw off();
        }
        if (yes.since(userId).isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "DIRECTIONS_YES_NEEDED",
                    "To show the way, your location and the salon's go to Google. Say yes first.");
        }
        ShopCard salon = salon(userId, salonId);
        double lat = fromLat.doubleValue();
        double lng = fromLng.doubleValue();
        double toLat = salon.latitude().doubleValue();
        double toLng = salon.longitude().doubleValue();
        int straight = (int) Math.round(metres(lat, lng, toLat, toLng));
        if (straight > FURTHEST_METRES) {
            throw noRoute();
        }
        Mode mode = straight < WALK_UNDER_METRES ? Mode.WALK : Mode.TWO_WHEELER;
        String language = users.language(userId);
        if (!places.tryAcquire()) {
            log.warn("Directions: {} questions to Google at once on this server, one more was turned away", AT_ONCE);
            throw unavailable();
        }
        try {
            count(userId, mode, comesToday(userId, salonId));
            GoogleRoutes.Route r = google.find(lat, lng, toLat, toLng, mode, language).orElseThrow(Directions::noRoute);
            return new Way(mode, r.metres(), r.seconds(), r.line(), r.warnings(), straight, bearing(lat, lng, toLat, toLng));
        } catch (GoogleRoutes.NoAnswer e) {
            throw unavailable();
        } finally {
            places.release();
        }
    }

    /** A live one; or one being looked at again, for who has a booking there. */
    private ShopCard salon(UUID userId, UUID salonId) {
        return shops.find(salonId).filter(c -> "SALON".equals(c.type())).filter(c -> !reviewAccounts.hiddenFrom(userId, salonId))
                .filter(c -> "APPROVED".equals(c.status()) || appointments.forCustomer(userId, true, clock.instant(), null, AHEAD).stream()
                        .anyMatch(a -> a.shopId().equals(salonId)))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon."));
    }

    /** One question to Google. Counted also when it then fails: Google may have counted it. A refusal here uses nothing up. */
    private void count(UUID userId, Mode mode, boolean comesToday) {
        int most = mode == Mode.WALK ? walksPerDay : twoWheelersPerDay;
        if (most <= 0) {
            throw off();
        }
        String today = mode + ":" + LocalDate.now(clock.withZone(GOOGLE_ZONE));
        String everybody = "directions-day:" + today;
        String looking = "directions-looking:" + today;   // of them, those without a booking there today
        int mostLooking = (most + 1) / 2;
        if (limits.current(everybody) >= most || !comesToday && limits.current(looking) >= mostLooking) {
            throw limit(untilGooglesMidnight());
        }
        String day = "directions-user:" + userId;
        if (!limits.tryHit(day, PER_DAY, Duration.ofDays(1))) {
            limits.giveBack(day);
            throw limit(limits.secondsLeft(day));
        }
        // Others may have come between the look above and these
        if (!comesToday && limits.hit(looking, Duration.ofHours(25)) > mostLooking) {
            limits.giveBack(looking);
            limits.giveBack(day);
            log.warn("Directions: today's {} {} ways for people without a booking are used up", mostLooking, mode);
            throw limit(untilGooglesMidnight());
        }
        if (limits.hit(everybody, Duration.ofHours(25)) > most) {
            limits.giveBack(everybody);
            if (!comesToday) {
                limits.giveBack(looking);
            }
            limits.giveBack(day);
            log.warn("Directions: today's {} {} ways are used up", most, mode);
            throw limit(untilGooglesMidnight());
        }
    }

    private boolean comesToday(UUID userId, UUID salonId) {
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        return appointments.forCustomer(userId, true, now, null, AHEAD).stream().anyMatch(a -> a.shopId().equals(salonId)
                && LocalDate.ofInstant(a.startsAt(), SalonTime.ZONE).equals(today));
    }

    private long untilGooglesMidnight() {
        Instant now = clock.instant();
        return Math.max(1, Duration.between(now, LocalDate.ofInstant(now, GOOGLE_ZONE).plusDays(1).atStartOfDay(GOOGLE_ZONE).toInstant())
                .toSeconds());
    }

    static double metres(double lat1, double lng1, double lat2, double lng2) {
        double a = Math.toRadians(lat1);
        double b = Math.toRadians(lat2);
        double h = Math.pow(Math.sin((b - a) / 2), 2) + Math.cos(a) * Math.cos(b) * Math.pow(Math.sin(Math.toRadians(lng2 - lng1) / 2), 2);
        return 2 * 6_371_000 * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    /** Where to look, 0 to 359, 0 north. */
    static int bearing(double lat1, double lng1, double lat2, double lng2) {
        double a = Math.toRadians(lat1);
        double b = Math.toRadians(lat2);
        double d = Math.toRadians(lng2 - lng1);
        double angle = Math.toDegrees(Math.atan2(Math.sin(d) * Math.cos(b), Math.cos(a) * Math.sin(b) - Math.sin(a) * Math.cos(b) * Math.cos(d)));
        return Math.floorMod(Math.round(angle), 360);
    }

    private static ApiException off() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "DIRECTIONS_OFF", "The way isn't shown now. Use the address.");
    }

    private static ApiException limit(long seconds) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "DIRECTIONS_LIMIT", "The way can't be shown again now. Use the address.")
                .retryAfter(seconds);
    }

    private static ApiException noRoute() {
        return new ApiException(HttpStatus.CONFLICT, "NO_ROUTE", "No way was found. Use the address.");
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "DIRECTIONS_UNAVAILABLE",
                "The way can't be shown right now. Use the address, or try again.");
    }
}

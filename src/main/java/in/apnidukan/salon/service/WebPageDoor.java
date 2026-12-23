package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Who may read the salon web page's data: only our website's server, which sends our secret ({@link #HEADER}). Nobody signs
 * in there, so this is the one thing between the open internet and it; Cloudflare's own header isn't enough, as Cloudflare
 * adds that to everybody's request. Checked before anything is read, in this order:
 * <ol>
 *   <li>switched off, or no secret set: 503 WEB_PAGE_OFF;</li>
 *   <li>no secret sent, or a wrong one: 403 BAD_SECRET (compared in constant time; logged at most once a minute, never the
 *       value);</li>
 * </ol>
 * After either the website shows its general page.
 *
 * <p>Then what costs us something is counted, in a minute and all visitors together (a visitor's own limit is Cloudflare's:
 * every read here comes from our website): a live salon's page or day worked out ({@link #count}, 429 TOO_MANY_REQUESTS), and,
 * under a small number of its own, a link looked up that names no live salon ({@link #mayLookUp}). An answer we still have,
 * and a link known to be made up, count for nothing: one visitor can't use up everybody's.
 */
@Component
public class WebPageDoor {

    private static final Logger log = LoggerFactory.getLogger(WebPageDoor.class);

    public static final String HEADER = "X-Clozest-Web-Page";
    /** A shorter secret could be guessed: it counts as none. */
    static final int SHORTEST = 32;
    private static final String KEY = "salon-web-page";
    private static final String UNKNOWN = "salon-web-page-unknown";
    /** New salons, and ones that are gone: a handful a minute. */
    static final int UNKNOWN_PER_MINUTE = 120;
    private static final long REPORT_EVERY_MILLIS = 60_000;

    private final boolean enabled;
    private final List<byte[]> secrets;
    private final int perMinute;
    private final RateLimiter limits;
    private final Clock clock;
    private final AtomicLong refused = new AtomicLong();
    private final AtomicLong lastReport = new AtomicLong();

    public WebPageDoor(@Value("${app.salon.web-page.enabled:true}") boolean enabled,
                       @Value("${app.salon.web-page.secret:}") String secret,
                       @Value("${app.salon.web-page.per-minute:1200}") int perMinute, RateLimiter limits, Clock clock) {
        this.enabled = enabled;
        List<String> given = Arrays.stream(secret.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        this.secrets = given.stream().filter(s -> s.length() >= SHORTEST)
                .map(s -> s.getBytes(StandardCharsets.UTF_8)).toList();
        if (secrets.size() < given.size()) {
            log.error("SALON_WEB_PAGE_SECRET has a value shorter than {} characters: it isn't used", SHORTEST);
        }
        this.perMinute = perMinute;
        this.limits = limits;
        this.clock = clock;
    }

    void check(String sent) {
        if (!enabled || secrets.isEmpty()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "WEB_PAGE_OFF", "The salon web page is off.")
                    .retryAfter(300);
        }
        if (!matches(sent)) {
            report();
            throw new ApiException(HttpStatus.FORBIDDEN, "BAD_SECRET", "Not our website's secret.");
        }
    }

    /** One page or day of a live salon is being worked out. 429 TOO_MANY_REQUESTS. */
    void count() {
        try {
            if (!limits.tryHit(KEY, perMinute, Duration.ofMinutes(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "Too many salon pages at once. Wait a few seconds and try again.")
                        .retryAfter(limits.secondsLeft(KEY));
            }
        } catch (DataAccessException redisDown) {
            // Not counted: how many are worked out at once is still limited (SalonWebPage)
            log.warn("Redis didn't answer the web-page count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }

    /** Whether a link that names no salon we know of may be looked up. */
    boolean mayLookUp() {
        try {
            return limits.tryHit(UNKNOWN, UNKNOWN_PER_MINUTE, Duration.ofMinutes(1));
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the web-page count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
            return true;
        }
    }

    private boolean matches(String sent) {
        if (sent == null) {
            return false;
        }
        byte[] given = sent.strip().getBytes(StandardCharsets.UTF_8);
        boolean ok = false;
        for (byte[] secret : secrets) {
            ok |= MessageDigest.isEqual(secret, given);   // every value compared: the time doesn't tell which
        }
        return ok;
    }

    private void report() {
        long total = refused.incrementAndGet();
        long now = clock.millis();
        long last = lastReport.get();
        if (now - last >= REPORT_EVERY_MILLIS && lastReport.compareAndSet(last, now)) {
            log.warn("Salon web page: reads refused for a missing or wrong {} so far: {}", HEADER, total);
        }
    }
}

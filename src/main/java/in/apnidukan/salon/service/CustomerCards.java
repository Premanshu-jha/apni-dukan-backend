package in.apnidukan.salon.service;

import in.apnidukan.common.context.MessageCards.MessageCard;
import in.apnidukan.common.context.SupportReports;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.common.text.TextCleaner;
import in.apnidukan.salon.api.SalonOwnCardViews.OpenedCard;
import in.apnidukan.salon.api.SalonOwnCardViews.Report;
import in.apnidukan.salon.api.SalonOwnCardViews.ReportReason;
import in.apnidukan.salon.api.SalonOwnCardViews.Reported;
import in.apnidukan.salon.api.SalonOwnCardViews.SeenCard;
import in.apnidukan.salon.domain.CardDid;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.CardSendStore.View;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * A salon's card in a customer's message: opened, counted, and "Tell us". Only ever their own cards: another person's is
 * 404, or ignored when counting, so nobody can invent views. The salon gets totals only (SalonOwnCards).
 */
@Service
public class CustomerCards {

    static final int COUNTS_PER_MINUTE = 60;
    /** Cards one person can tell us about in 24 hours. */
    static final int REPORTS_A_DAY = 10;
    private static final Duration SECOND_TAP = Duration.ofMinutes(1);
    /** The app's screen a report is from, for our team. */
    static final String ABOUT = "salon-card";
    private static final Logger log = LoggerFactory.getLogger(CustomerCards.class);

    private final OwnCardReads reads;
    private final CardSendStore sends;
    private final SalonOwnCards cards;
    private final SupportReports support;
    private final Notifications notifications;
    private final AppointmentStore appointments;
    private final BookingService bookings;
    private final RateLimiter limits;
    private final Clock clock;

    public CustomerCards(OwnCardReads reads, CardSendStore sends, SalonOwnCards cards, SupportReports support,
                         Notifications notifications,
                         AppointmentStore appointments, BookingService bookings, RateLimiter limits, Clock clock) {
        this.reads = reads;
        this.sends = sends;
        this.cards = cards;
        this.support = support;
        this.notifications = notifications;
        this.appointments = appointments;
        this.bookings = bookings;
        this.limits = limits;
        this.clock = clock;
    }

    /** The card as it may be seen now, with its link and the salon's number. 404 CARD_NOT_FOUND. */
    @Transactional(readOnly = true)
    public OpenedCard open(UUID userId, UUID id) {
        bookings.requireReadsLeft(userId);
        View v = find(userId, id);
        MessageCard p = reads.picture(v);
        return new OpenedCard(v.id(), v.kind(), p.available(), p.design(), p.line(), p.words(), p.services(),
                p.photoUrl(), p.madeWithAi(), p.salon(), v.available() ? v.link() : null,
                v.available() && v.phoneOf() != null ? cards.phoneOf(v.phoneOf()) : null, v.reported());
    }

    /** What they did with their cards; each step counts once, whoever sends it how often. 429 TOO_MANY_REQUESTS. */
    @Transactional
    public void seen(UUID userId, List<SeenCard> what) {
        requireCountsLeft(userId);
        appointments.lockCustomer(userId);   // two phones one after the other, and never beside an account deletion
        Instant now = now();
        for (CardDid did : CardDid.values()) {
            List<UUID> ids = what.stream().filter(s -> s.what() == did).map(SeenCard::id).distinct().sorted().toList();
            if (!ids.isEmpty()) {
                sends.did(userId, ids, did, now);
            }
        }
    }

    /**
     * "Tell us": their own message in the chat with Clozest support; again for the same card too, also with another reason. Under the person's lock (also taken by an
     * account deletion, before the helpdesk's), so two taps at once write one and the day's limit holds. 404
     * CARD_NOT_FOUND, 429 TOO_MANY_REPORTS, and the chat's own limits.
     */
    @Transactional
    public Reported report(UUID userId, UUID id, Report in) {
        bookings.requireReadsLeft(userId);
        appointments.lockCustomer(userId);
        bookings.requireLiveAccount(userId);
        View v = find(userId, id);
        Optional<CardSendStore.Told> before = sends.told(userId, id);
        Instant now = now();
        if (twice(before, in, now)) {
            return new Reported(true);
        }
        tell(userId, before.isEmpty() ? id : UUID.randomUUID(), "About the card from " + v.salonName(), in, now);
        sends.report(userId, id, in.reason().name(), now);
        if (in.reason() == ReportReason.NOT_RIGHT) {
            notifications.listsChanged(List.of(userId));   // they don't see it any more, at once
        }
        return new Reported(true);
    }

    /** A second tap, or the same sent again: one message. */
    static boolean twice(Optional<CardSendStore.Told> before, Report in, Instant now) {
        return before.filter(t -> t.lastReason().equals(in.reason().name()) && t.at().isAfter(now.minus(SECOND_TAP))).isPresent();
    }

    /**
     * Writes it into their chat with support; the caller holds the person's lock and keeps the report. An ad's report comes
     * here too (SalonAds). 429 TOO_MANY_REPORTS past {@link #REPORTS_A_DAY} of both.
     * @param id the report's own: the same twice is one message
     */
    void tell(UUID userId, UUID id, String about, Report in, Instant now) {
        if (sends.reportsSince(userId, now.minus(Duration.ofDays(1))) >= REPORTS_A_DAY) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REPORTS",
                    "You've told us about many cards today. We'll look at those first.").retryAfter(3600);
        }
        support.fromCustomer(userId, id, text(about, in), ABOUT);
    }

    /** In English, as our team reads it, and then the customer's own words. */
    private static String text(String about, Report in) {
        String what = switch (in.reason()) {
            case NOT_RIGHT -> "This picture, video or page isn't right to show.";
            case NOT_AS_SHOWN -> "The price or the salon isn't as shown.";
            case SOMETHING_ELSE -> "Something else.";
        };
        String first = about + ": " + what;
        String own = in.message() == null ? "" : TextCleaner.tidy(in.message());
        return own.isEmpty() ? first : first + "\n" + own;
    }

    private View find(UUID userId, UUID id) {
        return reads.view(userId, id).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CARD_NOT_FOUND",
                "This card isn't here any more."));
    }

    /** While Redis doesn't answer they are let through: a count sent again changes nothing. */
    void requireCountsLeft(UUID userId) {
        String key = "card-seen:" + userId;
        try {
            if (!limits.tryHit(key, COUNTS_PER_MINUTE, Duration.ofMinutes(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "Too many tries. Wait a few seconds and try again.").retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the cards' count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

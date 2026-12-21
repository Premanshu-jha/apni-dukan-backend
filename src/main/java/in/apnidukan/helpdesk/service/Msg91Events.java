package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.WhatsAppDeliveries;
import in.apnidukan.common.context.WhatsAppReplies;
import in.apnidukan.helpdesk.repo.Msg91EventStore;
import in.apnidukan.helpdesk.repo.Msg91EventStore.Claimed;
import in.apnidukan.helpdesk.repo.Msg91EventStore.Event;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Handles what MSG91's webhook kept ({@link Msg91Webhook}), after it has answered: every few seconds on every server,
 * each event taken by one server (FOR UPDATE SKIP LOCKED) and handled in its own transaction. Handling twice changes
 * nothing (reports go forward only, words by their own time), so an event taken again after its server stopped is safe.
 * <ul>
 *   <li>A delivery report: recorded on our message (WhatsAppDeliveries, the salon module), forward only and only when our
 *       id and the number match. One that comes before our own send is recorded (MSG91 answered us after its report) is
 *       tried again after 10 s, 30 s, 2, 10 and 30 minutes, then dropped. A report naming both the number and Meta's user
 *       id teaches which phone that user id is.</li>
 *   <li>STOP or START: only the phone's newest word by the event's own time is acted on, so an older START never undoes
 *       a newer STOP. STOP: on the one opt-out list (whatsapp_opt_outs) and every salon's waiting WhatsApp messages
 *       cancelled (WhatsAppReplies). START: off the list only if the STOP there is older; it is never a yes.</li>
 * </ul>
 * Never logs a number.
 */
@Service
public class Msg91Events {

    private static final Logger log = LoggerFactory.getLogger(Msg91Events.class);
    /** Events taken at a time per server. */
    static final int BATCH = 20;
    /** An event is held this long while it is handled (another server takes it again after that). */
    static final Duration CLAIM = Duration.ofMinutes(2);
    /** Waits before trying a report again whose message isn't recorded as sent yet; after the last, it is dropped. */
    static final List<Duration> BACKOFF = List.of(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(2),
            Duration.ofMinutes(10), Duration.ofMinutes(30));
    /** Taken this many times without an outcome (its handler kept stopping): given up, logged. */
    static final int MAX_ATTEMPTS = 10;
    /** Events are kept this long (as the support inbox's: MSG91's late retries are still recognised). */
    static final Duration KEPT = Duration.ofDays(8);
    /** A user id not seen for this long is forgotten. */
    static final Duration USER_IDS_KEPT = Duration.ofDays(90);

    private final Msg91EventStore store;
    private final WhatsAppDeliveries deliveries;
    private final List<WhatsAppReplies> replies;
    private final Msg91Settings settings;
    private final TransactionOperations transactions;
    private final Clock clock;
    private final boolean jobs;

    public Msg91Events(Msg91EventStore store, WhatsAppDeliveries deliveries, List<WhatsAppReplies> replies,
                       Msg91Settings settings, TransactionOperations transactions, Clock clock,
                       @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.store = store;
        this.deliveries = deliveries;
        this.replies = List.copyOf(replies);
        this.settings = settings;
        this.transactions = transactions;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 5_000, initialDelay = 25_000)
    public void scheduled() {
        if (jobs && settings.on()) {
            drain();
        }
    }

    /** Hourly: old events, words and user ids go (personal data kept no longer than it is needed). */
    @Scheduled(cron = "0 41 * * * *")
    public void purge() {
        if (!jobs) {
            return;
        }
        Instant now = clock.instant();
        while (Boolean.TRUE.equals(transactions.execute(s -> store.purge(now.minus(KEPT), 1000) == 1000))) {
            // the next 1000
        }
        while (Boolean.TRUE.equals(transactions.execute(s -> store.forgetWords(now.minus(KEPT), 1000) == 1000))) {
            // the next 1000
        }
        while (Boolean.TRUE.equals(transactions.execute(s -> store.forgetUserIds(now.minus(USER_IDS_KEPT), 1000)
                == 1000))) {
            // the next 1000
        }
    }

    /** Handles events until none is due. Returns how many were handled. Called by tests. */
    public int drain() {
        int handled = 0;
        while (true) {
            Instant now = clock.instant();
            List<Claimed> claimed = transactions.execute(s -> store.claim(now, now.plus(CLAIM), BATCH));
            if (claimed == null || claimed.isEmpty()) {
                return handled;
            }
            for (Claimed c : claimed) {
                if (c.attempts() > MAX_ATTEMPTS) {
                    transactions.executeWithoutResult(s -> store.done(c.event().key()));
                    log.error("An MSG91 WhatsApp event was given up after {} tries", MAX_ATTEMPTS);
                    continue;
                }
                try {
                    transactions.executeWithoutResult(s -> handle(c));
                    handled++;
                } catch (RuntimeException e) {
                    // left claimed: taken again when its claim runs out
                    log.warn("An MSG91 WhatsApp event couldn't be handled now: {}", e.getClass().getSimpleName());
                }
            }
        }
    }

    private void handle(Claimed c) {
        Event e = c.event();
        Instant now = clock.instant();
        if ("WORD".equals(e.kind())) {
            word(e, now);
            store.done(e.key());
            return;
        }
        WhatsAppDeliveries.Outcome outcome = deliveries.delivery(e.ourId(), e.phone(), e.state(), e.code(), e.at());
        if (outcome == WhatsAppDeliveries.Outcome.NOT_YET && c.attempts() <= BACKOFF.size()) {
            store.later(e.key(), now.plus(BACKOFF.get(c.attempts() - 1)));
            return;
        }
        if (outcome == WhatsAppDeliveries.Outcome.RECORDED && e.phone() != null && e.bsuid() != null) {
            store.learnUserId(e.bsuid(), e.phone(), now);   // our own message to this phone: the user id is theirs
        }
        if (outcome != WhatsAppDeliveries.Outcome.RECORDED) {
            log.info("An MSG91 WhatsApp report was ignored: {}", outcome);
        }
        store.done(e.key());
    }

    /** STOP or START, if it is the phone's newest word (see the class comment). */
    private void word(Event e, Instant now) {
        Optional<String> phone = Optional.ofNullable(e.phone()).or(() -> store.phoneOfUserId(e.bsuid()));
        if (phone.isEmpty()) {
            log.warn("A WhatsApp {} named only a user id we can't link to a number: not acted on", e.state());
            return;
        }
        String mobile = phone.get();
        if (!store.newestWord(mobile, e.state(), e.at())) {
            return;   // a newer word of theirs was acted on already
        }
        if ("STOP".equals(e.state())) {
            store.optOut("91" + mobile, e.at());
            replies.forEach(r -> r.stopped(mobile, now, true));
        } else if (store.optIn("91" + mobile, e.at())) {
            replies.forEach(r -> r.started(mobile, now));
        }
    }
}

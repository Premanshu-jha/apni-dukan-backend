package in.apnidukan.helpdesk.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.SupportEmails;
import in.apnidukan.helpdesk.repo.TicketStore;
import in.apnidukan.helpdesk.repo.TicketStore.Outgoing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Sends the tickets' emails (acknowledgements, replies) queued with the change that made them, every 15 seconds,
 * on one copy of the backend at a time. A refused or failed send is tried again after 1, 5 and 15 minutes, then
 * marked FAILED, which the ticket shows (support then reaches the person another way). Each email is claimed for 2
 * minutes before sending, so a copy that dies mid-round leaves it to the next round, not to be sent twice by two
 * copies at once. Never logs addresses or text.
 */
@Component
public class TicketEmailJob {

    private static final Logger log = LoggerFactory.getLogger(TicketEmailJob.class);
    /**
     * One email is claimed right before it is sent, for this long (one send takes at most about 20 s), counted on the
     * database's clock: if this copy dies mid-send, another takes it over this long after, by real time.
     */
    static final Duration CLAIM = Duration.ofMinutes(2);
    /** A round stops starting new sends after this, well inside its 5-minute lease. */
    static final Duration ROUND = Duration.ofMinutes(3);
    /** Wait before the 2nd, 3rd and 4th try; after the 4th it is FAILED. */
    static final List<Duration> BACKOFF = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5),
            Duration.ofMinutes(15));
    /**
     * Claims at most this many times: the 4 tries above, and 2 more for a send cut off without an outcome (the copy
     * stopped mid-send). Past it, an email that kept stopping the sender is FAILED, as one the provider kept refusing,
     * not claimed again every 2 minutes for ever.
     */
    public static final int MAX_ATTEMPTS = BACKOFF.size() + 3;
    /**
     * Emails claimed at a time: one, claimed right before it is sent, so no claim runs out while it waits behind
     * others (a send can take about 20 s; the claim is 2 minutes).
     */
    static final int PER_CLAIM = 1;

    private final TicketStore store;
    private final SupportEmails emails;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean enabled;

    public TicketEmailJob(TicketStore store, SupportEmails emails, JobLeases leases, Clock clock,
                          @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.store = store;
        this.emails = emails;
        this.leases = leases;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 25_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("ticket-emails", Duration.ofMinutes(5), this::runOnce);
        }
    }

    /**
     * One round: sends what is due, one email at a time, each claimed just before it is sent (so no claim runs out
     * while it waits behind others), until none is due or the round's time is up (tests call it directly). Returns how
     * many were sent.
     */
    public int runOnce() {
        giveUpStuck();
        int sent = 0;
        long started = System.nanoTime();
        while (System.nanoTime() - started < ROUND.toNanos()) {
            List<Outgoing> due = store.claimDue(clock.instant(), CLAIM, PER_CLAIM, MAX_ATTEMPTS);
            if (due.isEmpty()) {
                break;
            }
            sent += sendAll(due);
        }
        return sent;
    }

    /**
     * Sends every email claimed: one left unsent would wait out its claim before anyone tried it again. A database
     * error on one (recording its outcome) is logged and the rest still go; that one keeps its claim and is tried again
     * when the claim runs out. If the round stops anyway (an Error), the ones not reached are given back at once.
     */
    int sendAll(List<Outgoing> due) {
        int sent = 0;
        int next = 0;
        try {
            while (next < due.size()) {
                Outgoing e = due.get(next++);
                try {
                    if (send(e)) {
                        sent++;
                    }
                } catch (RuntimeException ex) {
                    log.error("Ticket email couldn't be recorded (tried again when its claim runs out): {}",
                            ex.getClass().getSimpleName());
                }
            }
        } finally {
            if (next < due.size()) {
                store.releaseEmails(due.subList(next, due.size()).stream().map(Outgoing::id).toList());
            }
        }
        return sent;
    }

    /** Emails claimed MAX_ATTEMPTS times without an outcome: FAILED, and the ticket's history says so. */
    private void giveUpStuck() {
        Instant now = clock.instant();
        for (TicketStore.GivenUp g : store.giveUpEmails(MAX_ATTEMPTS)) {
            store.addEvent(g.ticketId(), null, "EMAIL_FAILED", "Our email \"" + g.subject() + "\" could not be sent",
                    now);
            log.error("Ticket email given up after {} claims without an outcome", MAX_ATTEMPTS);
        }
    }

    private boolean send(Outgoing e) {
        try {
            emails.send(e.id().toString(), e.to(), e.subject(), e.body(), "ticket email", e.automatic());
        } catch (RuntimeException ex) {
            Instant now = clock.instant();
            if (e.attempts() > BACKOFF.size()) {
                if (store.markFailed(e.id())) {
                    store.addEvent(e.ticketId(), null, "EMAIL_FAILED",
                            "Our email \"" + e.subject() + "\" could not be sent", now);
                }
                log.error("Ticket email given up after {} tries: {}", e.attempts(), ex.getClass().getSimpleName());
            } else {
                store.retryAt(e.id(), now.plus(BACKOFF.get(e.attempts() - 1)));
                log.warn("Ticket email failed (try {}), trying again later: {}", e.attempts(),
                        ex.getClass().getSimpleName());
            }
            return false;
        }
        // Sent: recorded outside the failure handling, so a failure to record is never taken for a failed send
        store.markSent(e.id(), clock.instant());
        return true;
    }
}

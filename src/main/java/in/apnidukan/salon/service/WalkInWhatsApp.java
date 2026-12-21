package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.WhatsAppOptOuts;
import in.apnidukan.common.context.WhatsAppReplies;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.WhatsAppTemplates;
import in.apnidukan.common.notify.WhatsAppTemplates.Kind;
import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.domain.AppointmentStatus;
import in.apnidukan.salon.domain.SalonPlan;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.BirthdayStore;
import in.apnidukan.salon.repo.CustomerStore;
import in.apnidukan.salon.repo.WalkInWhatsAppStore;
import in.apnidukan.salon.repo.WalkInWhatsAppStore.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * WhatsApp to walk-ins who said yes at a salon (Grow and Pro), from the one Clozest number, paid by Clozest (see
 * "Grow and Pro features" in the README):
 * <ul>
 *   <li>T1, a kept time today: an hour before it, only when kept more than 75 minutes ahead (as bookings'
 *       reminders);</li>
 *   <li>T2, come back: at 10:00 India time when the services' come-back days (or, on Grow and Pro, the customer's own
 *       usual gap) have passed, unless they came again since;</li>
 *   <li>T3, a birthday wish at 10:00 India time on the day (BirthdayJob);</li>
 *   <li>T4, the answer to START.</li>
 * </ul>
 * Every message is queued (whatsapp_messages) and checked again just before it goes: the number hasn't replied STOP
 * (one list for every salon), the salon is live (APPROVED: a suspended, sent-back or closed salon sends nothing,
 * SALON_NOT_LIVE; nor is anything queued for it: Nikhil's N2), the salon's plan has WhatsApp and its monthly cap isn't used up (Grow 150, Pro 300; the
 * trial, Pro otherwise, keeps Grow's: SalonFeatures.cap(UUID); counted under the month row's lock, so two servers never pass it together), the salon's yes for
 * the number is still there and its words cover the message (the first words cover reminders only: M2), and for T1
 * that the kept time is still the same. No SMS instead, ever (M7). Not set up yet (no provider or no template
 * named: WhatsAppTemplates.ready): nothing is sent, the message is marked NOT_SET_UP, and nothing else changes (app
 * customers get their app notifications as always). The first message to a number takes its template's form with the
 * notice line (Pooja's W4).
 */
@Component
public class WalkInWhatsApp implements WhatsAppReplies, in.apnidukan.common.context.WalkInWhatsAppLive {

    private static final Logger log = LoggerFactory.getLogger(WalkInWhatsApp.class);

    /** A kept time is reminded about this long before it... */
    static final Duration REMIND_BEFORE = Duration.ofHours(1);
    /** ...only if it was kept more than this far ahead (as bookings: SalonNotices). */
    static final Duration REMIND_IF_AHEAD = Duration.ofMinutes(75);
    /** Come-back and birthday messages go only in these hours (India time). */
    static final LocalTime FROM = LocalTime.of(9, 0);
    static final LocalTime UNTIL = LocalTime.of(21, 0);
    /**
     * A claimed message not finished within this (its server stopped): taken again if its provider was never asked,
     * else UNKNOWN, never sent again (N4). Each message is claimed on its own, just before it is decided and sent
     * (S1), so a claim is held for one provider call (at most 20 seconds), never for a batch.
     */
    static final Duration CLAIM = Duration.ofMinutes(10);
    /** Messages claimed at a time (as the helpdesk's WhatsAppSendJob): one. */
    static final int PER_CLAIM = 1;
    /** A round sends for at most this long: well inside CLAIM and the job's lease. */
    static final Duration ROUND = Duration.ofMinutes(4);
    /** F3: T1 to T3 from one salon to one number: at most this many an India day... */
    static final int PER_NUMBER_DAY = 1;
    /** ...and this many an India month. */
    static final int PER_NUMBER_MONTH = 4;
    /** A3: the plain reply to STOP (Pooja's T5, design/policy-plans d9937c9 §3.6). */
    static final String STOP_REPLY = "Done. You won't get WhatsApp messages from Clozest any more. To get them again, "
            + "send START to this number.";
    /** Tries before a message the provider keeps refusing for now is given up. */
    static final int MAX_TRIES = 5;
    static final int BATCH = 50;
    private static final Duration MAX_ROUND = Duration.ofMinutes(5);
    /** A thank-you goes in these hours (India time); outside them, at the next 10:00. */
    static final LocalTime THANKS_FROM = LocalTime.of(10, 0);
    /** A come-back reminder or a birthday wish never goes before this, nor before its salon opens that day. */
    static final LocalTime EARLIEST = LocalTime.of(8, 0);
    /** A thank-you not sent this long after it was queued is dropped (TOO_LATE). */
    static final Duration THANKS_DROP = Duration.ofDays(3);
    /** A come-back reminder not sent this long after it was due is dropped (TOO_LATE). */
    static final Duration COME_BACK_DROP = Duration.ofDays(7);
    /** A message waiting for another salon's to the same person goes first is looked at again this soon. */
    static final Duration AFTER_ANOTHER = Duration.ofMinutes(1);
    private static final List<String> WISHES = List.of("BIRTHDAY", "APP_WISH");
    private static final List<String> COME_BACKS = List.of("COME_BACK");
    private static final DateTimeFormatter TWELVE_HOUR = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
            .withZone(SalonTime.ZONE);

    private final WalkInWhatsAppStore store;
    private final CustomerStore customers;
    private final BirthdayStore birthdays;
    private final AppointmentStore appointments;
    private final SalonFeatures features;
    private final ShopDirectory shops;
    private final WhatsAppTemplates templates;
    private final WhatsAppOptOuts optOuts;
    private final JobLeases leases;
    private final LongStatements statements;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean jobs;
    private final in.apnidukan.common.notify.Notifications notifications;
    /** Between two salons' come-back reminders, or birthday wishes, to the same person on one day. */
    private final Duration gap;
    /** Birthday wishes to one person in a day at most; the salons visited longest ago are left out. */
    private final int wishesADay;
    /** Come-back reminders to one person in a day at most; the others move to the next day. */
    private final int comeBacksADay;

    public WalkInWhatsApp(WalkInWhatsAppStore store, CustomerStore customers, BirthdayStore birthdays,
                          AppointmentStore appointments, SalonFeatures features, ShopDirectory shops,
                          WhatsAppTemplates templates, WhatsAppOptOuts optOuts, JobLeases leases, LongStatements statements, PlatformTransactionManager transactions,
                          Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs,
                          in.apnidukan.common.notify.Notifications notifications,
                          @Value("${app.whatsapp.walk-in.gap-hours:2}") long gapHours,
                          @Value("${app.whatsapp.walk-in.wishes-a-day:6}") int wishesADay,
                          @Value("${app.whatsapp.walk-in.come-backs-a-day:6}") int comeBacksADay) {
        this.store = store;
        this.customers = customers;
        this.birthdays = birthdays;
        this.appointments = appointments;
        this.features = features;
        this.shops = shops;
        this.templates = templates;
        this.optOuts = optOuts;
        this.leases = leases;
        this.statements = statements;
        this.transactions = new TransactionTemplate(transactions);
        this.clock = clock;
        this.jobs = jobs;
        this.notifications = notifications;
        if (gapHours < 1 || gapHours > 6 || wishesADay < 1 || comeBacksADay < 1) {
            throw new IllegalArgumentException("app.whatsapp.walk-in: gap-hours 1 to 6, and at least 1 a day");
        }
        this.gap = Duration.ofHours(gapHours);
        this.wishesADay = wishesADay;
        this.comeBacksADay = comeBacksADay;
    }

    /**
     * Deepak 3: the provider is set up and the kept-time reminder's templates are named, both the first message's form
     * and the later one's (application.properties' app.whatsapp.walk-in.templates). Until then nothing promises a
     * WhatsApp message: no reminder is queued or shown, the tick isn't offered, Due counts no walk-in as reminded.
     */
    @Override
    public boolean live() {
        return templates.ready(Kind.REMINDER, true) && templates.ready(Kind.REMINDER, false);
    }

    // ---------- queueing (in the caller's transaction) ----------

    /**
     * A walk-in kept for later today with a number that said yes: its T1 reminder an hour before, if it was kept more
     * than 75 minutes ahead. Returns when it is due to go (W07's line), or null when none is queued. Whether it really
     * goes is decided then (the cap, STOP, the salon still live, the plan, the time unchanged). A salon that isn't
     * live (SALON_NOT_LIVE) queues nothing.
     */
    public Instant queueKeptTime(Appointment walkIn, String phone, String salonName, String barberName,
                                 String language, Instant now) {
        if (!live()   // Deepak 3: WhatsApp isn't set up: no reminder is promised
                || walkIn.status() != AppointmentStatus.CONFIRMED
                || !walkIn.startsAt().isAfter(now.plus(REMIND_IF_AHEAD))
                || !store.salon(walkIn.shopId()).map(WalkInWhatsAppStore.Salon::live).orElse(false)
                || optOuts.stopped(phone) || capUsedUp(walkIn.shopId(), features.cap(walkIn.shopId()), now)
                || !customers.completedWalkIn(walkIn.shopId(), phone)) {
            return null;   // it wouldn't go: nothing is queued and the screen shows no reminder line
        }
        Instant at = walkIn.startsAt().minus(REMIND_BEFORE);
        store.queue(UUID.randomUUID(), walkIn.shopId(), phone, "REMINDER", walkIn.id(), language,
                List.of(salonName, TWELVE_HOUR.format(walkIn.startsAt()), barberName), at, now);
        return at;
    }

    /**
     * A walk-in with a number whose yes covers it: its thank-you when the services end (start + their total length; the
     * day screen's Finish, earlier, sends it then: {@link #thankAt}). Once per person and salon, ever, and never to a
     * number with a Clozest account: both decided when it is due, with everything else.
     */
    public void queueThankYou(Appointment walkIn, String phone, String salonName, String language, Instant now) {
        store.queue(UUID.randomUUID(), walkIn.shopId(), phone, "THANK_YOU", walkIn.id(), language, List.of(salonName),
                walkIn.endsAt(), now);
    }

    /** The walk-in's planned end moved (started late or early), or it was finished now: its thank-you goes then. */
    public void thankAt(UUID walkInId, Instant at, Instant now) {
        store.thankAt(walkInId, at, now);
    }

    /**
     * When each of these walk-ins' reminder is due to go, by walk-in: only one that would go as things are now (the
     * number hasn't sent STOP, the salon is live and its yes is still there, its plan has WhatsApp and this month's
     * messages aren't used up), so the screen never promises a reminder that won't come. It is checked again when it
     * goes.
     */
    public java.util.Map<UUID, Instant> remindersFor(java.util.Collection<UUID> walkInIds) {
        java.util.Map<UUID, Instant> out = new java.util.HashMap<>();
        if (!live()) {
            return out;   // Deepak 3: nothing would go, so no line says it will
        }
        Instant now = clock.instant();
        SalonFeatures.Cache plans = features.cache();
        java.util.Map<UUID, List<WalkInWhatsAppStore.Waiting>> bySalon = new java.util.LinkedHashMap<>();
        for (WalkInWhatsAppStore.Waiting w : store.remindersFor(walkInIds)) {
            bySalon.computeIfAbsent(w.shopId(), k -> new java.util.ArrayList<>()).add(w);
        }
        bySalon.forEach((shop, waiting) -> {
            java.util.Set<String> going = wouldGo(shop, waiting.stream().map(WalkInWhatsAppStore.Waiting::phone)
                    .toList(), now, plans);
            for (WalkInWhatsAppStore.Waiting w : waiting) {
                if (going.contains(w.phone())) {
                    out.put(w.walkInId(), w.sendAt());
                }
            }
        });
        return out;
    }

    /**
     * The Dashboard's "Clozest reminds" count: come-backs a message would really go to now. Sneha's A5b: decide() needs
     * the come-back's own template (its first-message form for a number never messaged, else the later one), so a
     * come-back whose template isn't named isn't counted, whatever the reminder's.
     */
    @Override
    public int wouldMessage(UUID shopId, java.util.Collection<String> phones) {
        if (!live()) {
            return 0;
        }
        boolean firstReady = templates.ready(Kind.COME_BACK, true);
        boolean laterReady = templates.ready(Kind.COME_BACK, false);
        if (!firstReady && !laterReady) {
            return 0;
        }
        java.util.Set<String> going = wouldGo(shopId, phones, clock.instant(), features.cache());
        if (firstReady && laterReady) {
            return going.size();
        }
        // One form named only: as decide() picks it, by whether the number was ever messaged
        return (int) going.stream().filter(p -> store.noticed(p) ? laterReady : firstReady).count();
    }

    /**
     * The one rule for whether a walk-in message from {@code shopId} to each number would go now (Sneha's A5), as
     * decide() checks it when it goes: the salon live, its plan with WhatsApp, this month's messages not used up; the
     * number not STOPped, under {@value #PER_NUMBER_DAY} an India day and {@value #PER_NUMBER_MONTH} an India month
     * from this salon, with the salon's yes (its latest row) and a completed walk-in there. Few reads for many
     * numbers. The kept-time reminder lines (remindersFor) and the Dashboard's "Clozest reminds" count use it.
     */
    java.util.Set<String> wouldGo(UUID shopId, java.util.Collection<String> phones, Instant now,
                                  SalonFeatures.Cache plans) {
        java.util.Set<String> numbers = new java.util.LinkedHashSet<>(phones);
        if (numbers.isEmpty() || !plans.plan(shopId).includes(SalonPlan.GROW)
                || !store.salon(shopId).map(WalkInWhatsAppStore.Salon::live).orElse(false)
                || capUsedUp(shopId, plans.cap(shopId), now)) {
            return java.util.Set.of();
        }
        numbers.removeAll(optOuts.stoppedAmong(numbers));
        LocalDate month = LocalDate.ofInstant(now, SalonTime.ZONE).withDayOfMonth(1);
        java.util.Map<String, int[]> sent = store.sentToNumbers(shopId, numbers, dayStart(now),
                month.atStartOfDay(SalonTime.ZONE).toInstant());
        numbers.removeIf(p -> {
            int[] n = sent.get(p);
            return n != null && (n[0] >= PER_NUMBER_DAY || n[1] >= PER_NUMBER_MONTH);
        });
        numbers.retainAll(customers.withWhatsAppYes(shopId, numbers));
        numbers.retainAll(customers.withCompletedWalkIn(shopId, numbers));
        return numbers;
    }

    /** Whether the salon's messages for this month (India time) are used up: always on Start (a cap of 0). */
    private boolean capUsedUp(UUID shopId, int cap, Instant now) {
        LocalDate month = LocalDate.ofInstant(now, SalonTime.ZONE).withDayOfMonth(1);
        return store.sentIn(shopId, month) >= cap;
    }

    /**
     * The salon's yes for this number ended (the tick taken off at a later walk-in): its kept times' waiting reminders
     * won't go (checked when they would), and their rows are written again so the day screens drop the lines.
     */
    public void touchKeptTimes(UUID shopId, String phone) {
        store.touchWaitingReminders(shopId, phone);
    }

    /** The kept time went (cancelled, started, moved): its reminder doesn't go. */
    public void cancelKeptTime(UUID walkInId, Instant now) {
        store.cancel("REMINDER", walkInId, now);
    }

    // ---------- STOP and START (WhatsAppReplies) ----------

    @Override
    public void stopped(String phone, Instant at, boolean theyWrote) {
        Instant now = clock.instant();
        store.touchWaitingReminders(null, phone);   // the day screens drop those reminder lines
        int cancelled = store.cancelForPhone(phone, now);
        int gone = birthdays.deleteForPhone(phone);   // M4: a STOP deletes the number's birthdays
        // A3: the plain reply, only to their own STOP (support's "Don't WhatsApp" sends nothing), once per STOP and
        // at most one an India day (a run of STOPs gets one); never counted against any salon's month
        if (theyWrote && !store.queuedSince(phone, "STOPPED", dayStart(now))) {
            // two STOPs at once on two servers: the day's unique key lets one in (L3); in the language of the
            // number's latest yes (Deepak 9/10: used when T5's template is approved in it, else English)
            String language = customers.latestYesLanguage(phone).orElse("en");
            store.queueOncePerDay(UUID.randomUUID(), phone, "STOPPED", language, indiaDay(now), now);
        }
        log.info("A number {} STOP: {} waiting WhatsApp messages cancelled, {} birthdays deleted",
                theyWrote ? "replied" : "was marked", cancelled, gone);
    }

    @Override
    public void started(String phone, Instant at) {
        Instant now = clock.instant();
        // N5: at most one T4 a number an India day (STOP and START again and again get one)
        if (store.queuedSince(phone, "STARTED", dayStart(now))) {
            return;
        }
        // T4: "You'll get WhatsApp messages from Clozest again", in the language of the number's latest yes (A6)
        String language = customers.latestYesLanguage(phone).orElse("en");
        // Neha's L3: two STARTs at once on two servers both pass the check above; the day's unique key lets one in
        store.queueOncePerDay(UUID.randomUUID(), phone, "STARTED", language, indiaDay(now), now);
    }

    /** The start of the India day {@code now} is in. */
    static Instant dayStart(Instant now) {
        return indiaDay(now).atStartOfDay(SalonTime.ZONE).toInstant();
    }

    /** The India day {@code now} is in. */
    static LocalDate indiaDay(Instant now) {
        return LocalDate.ofInstant(now, SalonTime.ZONE);
    }

    // ---------- sending ----------

    @Scheduled(fixedDelay = 30_000, initialDelay = 45_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("walk-in-whatsapp", MAX_ROUND, this::runOnce);
        }
    }

    /** One round: come-back reminders queued, then the due messages sent. Returns how many went. Called by tests. */
    public int runOnce() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        SalonFeatures.Cache plans = features.cache();
        // Queued when due, at any hour: each waits for its salon's opening when it is looked at
        int taken;
        do {
            taken = statements.run(() -> queueComeBacks(now, plans));
        } while (taken == BATCH);
        // N4: claims that ran out: back to waiting if never asked, else UNKNOWN (never sent again)
        Integer unknown = transactions.execute(s -> store.claimsRunOut(now.minus(CLAIM), now));
        if (unknown != null && unknown > 0) {
            log.warn("{} walk-in WhatsApp messages had no answer before their claim ran out: not sent again", unknown);
        }
        int sent = 0;
        long stopAt = System.nanoTime() + ROUND.toNanos();
        while (System.nanoTime() - stopAt < 0) {
            // S1: one at a time, each claimed at its own moment, so a claim covers one provider call
            Instant claimedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
            List<Message> due = statements.run(() -> store.claimDue(claimedAt, PER_CLAIM));
            if (due.isEmpty()) {
                break;
            }
            for (Message m : due) {
                sent += send(m, claimedAt, plans) ? 1 : 0;
            }
        }
        if (sent > 0) {
            log.info("Sent {} WhatsApp messages to walk-ins", sent);
        }
        return sent;
    }

    /** One batch of walk-ins' come-back reminders due: queued as T2 messages (checked again when they go). */
    private int queueComeBacks(Instant now, SalonFeatures.Cache plans) {
        List<WalkInWhatsAppStore.FollowUp> taken = store.takeFollowUps(now, BATCH);
        for (WalkInWhatsAppStore.FollowUp f : taken) {
            boolean own = f.ownGapAt() != null && plans.grow(f.shopId());
            Instant chosen = own ? f.ownGapAt() : f.remindAt();
            if (chosen == null) {
                continue;   // only the other time was set, and this salon doesn't use it
            }
            if (chosen.isAfter(now)) {
                store.putBack(f.appointmentId(), own ? null : f.remindAt(), own ? f.ownGapAt() : null);
                continue;
            }
            if (!f.salonLive() || f.visitedSince() || f.serviceNames().isEmpty() || !plans.grow(f.shopId())) {
                continue;   // gone, came again, nothing to come back for, or no WhatsApp on its plan
            }
            Optional<CustomerStore.WhatsAppYes> yes = customers.whatsAppYesOf(f.shopId(), f.phone());
            if (yes.isEmpty() || optOuts.stopped(f.phone())) {
                continue;
            }
            String salon = shops.find(f.shopId()).map(ShopDirectory.ShopCard::name).orElse("");
            store.queue(UUID.randomUUID(), f.shopId(), f.phone(), "COME_BACK", f.appointmentId(),
                    yes.get().language(), List.of(VisitFollowUpJob.services(f.serviceNames(),
                            Language.orEnglish(yes.get().language())), salon), now, now);
        }
        return taken.size();
    }

    /**
     * What happened to a message, decided in its own transaction just before it goes.
     * @param values the template's values (the first message's two links added: A1); null for the STOP reply
     */
    private record Decision(String status, String reason, Kind kind, boolean first, String language,
                            LocalDate month, Instant retryAt, List<String> values,
                            in.apnidukan.common.notify.Notifications.Notice notice) {

        Decision(String status, String reason, Kind kind, boolean first, String language, LocalDate month,
                 Instant retryAt, List<String> values) {
            this(status, reason, kind, first, language, month, retryAt, values, null);
        }

        static Decision skip(String reason) {
            return new Decision("SKIPPED", reason, null, false, null, null, null, null);
        }

        static Decision waitUntil(Instant at, String reason) {
            return new Decision("WAIT", reason, null, false, null, null, at, null);
        }

        /** In the person's Clozest app instead (their number has an account): no WhatsApp, no month's message taken. */
        static Decision inApp(in.apnidukan.common.notify.Notifications.Notice notice) {
            return new Decision("IN_APP", null, null, false, null, null, null, null, notice);
        }
    }

    /**
     * Checks one claimed message and sends it (the provider asked outside any transaction). True when it went.
     * {@code now}: the moment it was claimed.
     */
    private boolean send(Message m, Instant now, SalonFeatures.Cache plans) {
        Decision d = transactions.execute(s -> {
            Decision decided = decide(m, now, plans);
            // About to ask the provider: marked in the same transaction, so a claim running out after this point
            // makes the message UNKNOWN (never sent twice), and one running out before it lets it go once later
            if (decided != null && "SEND".equals(decided.status()) && !store.asking(m.id(), now, now)) {
                s.setRollbackOnly();   // the claim isn't this server's any more (a STOP, say): nothing taken
                return null;
            }
            return decided;
        });
        if (d == null) {
            return false;
        }
        if (d.retryAt() != null) {
            transactions.executeWithoutResult(s -> store.postpone(m.id(), d.retryAt(), d.reason(), now));
            return false;
        }
        if ("IN_APP".equals(d.status())) {
            transactions.executeWithoutResult(s -> {
                if (store.finish(m.id(), "IN_APP", null, null, now)) {
                    notifications.queue(d.notice());
                }
            });
            return true;
        }
        if (!"SEND".equals(d.status())) {
            transactions.executeWithoutResult(s -> store.finish(m.id(), d.status(), d.reason(), null, now));
            return false;
        }
        try {
            String id = d.values() == null ? templates.sendText(m.phone(), STOP_REPLY)
                    : templates.send(m.phone(), d.kind(), d.first(), d.language(), d.values());
            transactions.executeWithoutResult(s -> {
                // Only while the row is still this send's: support's delete (M11) or the salon's closing (M10) may
                // have ended it while the provider was asked, and then no first-notice record is written (N4)
                if (store.finish(m.id(), "SENT", null, id, now) && d.first()) {
                    store.markNoticed(m.phone(), now);
                }
            });
            return true;
        } catch (WhatsAppTemplates.Failed e) {
            transactions.executeWithoutResult(s -> {
                if (e.unknown()) {
                    // N4: no clear answer, so it may have gone: never sent again, and its month count stays
                    store.finish(m.id(), "UNKNOWN", e.reason(), null, now);
                    return;
                }
                if (m.shopId() != null && d.month() != null) {
                    store.giveBack(m.shopId(), d.month());   // a clear refusal: it didn't go, not counted
                }
                if (e.retryable() && m.tries() + 1 < MAX_TRIES) {
                    store.retryAt(m.id(), now.plus(Duration.ofMinutes(5L << Math.min(m.tries(), 4))), e.reason(),
                            now);
                } else {
                    store.finish(m.id(), "FAILED", e.reason(), null, now);
                }
            });
            log.warn("A walk-in WhatsApp message wasn't sent: {}", e.reason());
            return false;
        }
    }

    /** Every check before a message goes; takes one of the salon's month when it is to go. */
    private Decision decide(Message m, Instant now, SalonFeatures.Cache plans) {
        if (!store.stillClaimed(m.id(), now)) {
            return null;   // moved meanwhile (cancelled): nothing to do
        }
        if ("STOPPED".equals(m.kind())) {
            // A3: the reply to their STOP goes only while they are still stopped (a START since makes it wrong)
            if (!optOuts.stopped(m.phone())) {
                return Decision.skip("STARTED");
            }
            // Deepak 9/10: in the number's saved yes language when T5's template is approved in it; else the plain
            // English reply, as before
            if (!"en".equals(m.language()) && templates.ready(Kind.STOPPED, false, m.language())) {
                return new Decision("SEND", null, Kind.STOPPED, false, m.language(), null, null, List.of());
            }
            return templates.textReady() ? new Decision("SEND", null, null, false, "en", null, null, null)
                    : Decision.skip("NOT_SET_UP");
        }
        if ("APP_WISH".equals(m.kind())) {
            return appWish(m, now, plans);   // in the app only: a WhatsApp STOP doesn't touch it
        }
        // The STOP check first, before anything else (S2: a STOP after the claim still stops it)
        if (optOuts.stopped(m.phone())) {
            return Decision.skip("STOPPED");
        }
        // A salon's message whose salon row is gone is skipped, never sent: it would name no salon, and its first
        // message's link would say clozest.in/?from=0 (Rahul's review of #122). Not counted.
        Optional<WalkInWhatsAppStore.Salon> salon = m.shopId() == null ? Optional.empty() : store.salon(m.shopId());
        if (m.shopId() != null && salon.isEmpty()) {
            return Decision.skip("NO_SALON");
        }
        // N2: a salon suspended, sent back for a check or closed since the message was queued sends nothing. Not
        // counted
        if (salon.isPresent() && !salon.get().live()) {
            return Decision.skip("SALON_NOT_LIVE");
        }
        Kind kind;
        String language = m.language();
        if ("STARTED".equals(m.kind())) {
            kind = Kind.STARTED;
        } else {
            SalonPlan plan = plans.plan(m.shopId());
            if (!plan.includes(SalonPlan.GROW)) {
                return Decision.skip("PLAN");
            }
            Optional<CustomerStore.WhatsAppYes> yes = customers.whatsAppYesOf(m.shopId(), m.phone());
            if (yes.isEmpty()) {
                return Decision.skip("NO_YES");
            }
            if (!"THANK_YOU".equals(m.kind()) && !customers.completedWalkIn(m.shopId(), m.phone())) {
                // Only a number that really came (a completed walk-in at this salon) gets messages (Nikhil's F2)
                return Decision.skip("NO_VISIT");
            }
            language = yes.get().language();
            List<String> params = m.params();
            switch (m.kind()) {
                case "REMINDER" -> {
                    Optional<Appointment> a = appointments.find(m.refId());
                    if (a.isEmpty() || a.get().status() != AppointmentStatus.CONFIRMED
                            || !a.get().startsAt().minus(REMIND_BEFORE).equals(m.sendAt())) {
                        return Decision.skip("CHANGED");
                    }
                    if (!now.isBefore(a.get().startsAt())) {
                        return Decision.skip("LATE");
                    }
                    kind = Kind.REMINDER;
                    // A1: the barber it is with now (given to another barber since it was kept: his name), never the
                    // one written when it was queued
                    String barber = store.barberName(a.get().staffId()).orElse(null);
                    if (barber != null && params.size() >= 3 && !barber.equals(params.get(2))) {
                        List<String> current = new java.util.ArrayList<>(params);
                        current.set(2, barber);
                        params = List.copyOf(current);
                    }
                }
                case "THANK_YOU" -> {
                    // It brings walk-ins into the app: a number with an account gets none (its account is asked
                    // "How was your visit?" instead: VisitFollowUpJob)
                    if (store.accountOf(m.phone()).isPresent()) {
                        return Decision.skip("HAS_APP");
                    }
                    Optional<Appointment> a = appointments.find(m.refId());
                    if (a.isEmpty() || a.get().status() == AppointmentStatus.NO_SHOW
                            || a.get().status() == AppointmentStatus.CANCELLED_BY_SALON
                            || a.get().status() == AppointmentStatus.CANCELLED_BY_CUSTOMER
                            || a.get().status() == AppointmentStatus.REMOVED) {
                        return Decision.skip("CHANGED");   // cancelled or missed by then; still open, it goes
                    }
                    if (!yes.get().thankYou()) {
                        return Decision.skip("OLD_WORDS");
                    }
                    if (now.isAfter(m.createdAt().plus(THANKS_DROP))) {
                        return Decision.skip("TOO_LATE");
                    }
                    if (!thanksHours(now)) {
                        return Decision.waitUntil(nextMorning(now), "HOURS");
                    }
                    store.lockPerson(m.phone());
                    if (store.thanked(m.shopId(), m.phone(), m.id())) {
                        return Decision.skip("ALREADY_THANKED");   // once per person and salon, ever
                    }
                    kind = Kind.THANK_YOU;
                }
                case "COME_BACK" -> {
                    if (now.isAfter(m.createdAt().plus(COME_BACK_DROP))) {
                        return Decision.skip("TOO_LATE");
                    }
                    Decision window = comeBackWindow(m.shopId(), now);
                    if (window != null) {
                        return window;
                    }
                    Decision turn = turn(m, COME_BACKS, now, false);
                    if (turn != null) {
                        return turn;
                    }
                    kind = Kind.COME_BACK;
                }
                case "BIRTHDAY" -> {
                    if (!yes.get().birthdays()) {
                        return Decision.skip("OLD_WORDS");   // the first words cover reminders only (M2)
                    }
                    Decision timing = wishTiming(m, now);
                    if (timing != null) {
                        return timing;
                    }
                    kind = m.params().size() == 1 ? Kind.BIRTHDAY_NO_NAME : Kind.BIRTHDAY;
                }
                default -> {
                    return Decision.skip("UNKNOWN");
                }
            }
            // F3: at most 1 an India day and 4 an India month from this salon to this number, T1 to T3 together (in
            // the app too); a thank-you is apart from it
            LocalDate month = LocalDate.ofInstant(now, SalonTime.ZONE).withDayOfMonth(1);
            if (kind != Kind.THANK_YOU && (store.sentToNumberSince(m.shopId(), m.phone(), dayStart(now)) >= PER_NUMBER_DAY
                    || store.sentToNumberSince(m.shopId(), m.phone(),
                    month.atStartOfDay(SalonTime.ZONE).toInstant()) >= PER_NUMBER_MONTH)) {
                return Decision.skip("LIMIT");
            }
            // A number with a Clozest account gets a come-back or a wish in the app instead, from the same salon
            if (kind == Kind.COME_BACK || kind == Kind.BIRTHDAY || kind == Kind.BIRTHDAY_NO_NAME) {
                Optional<UUID> account = store.accountOf(m.phone());
                if (account.isPresent()) {
                    return Decision.inApp(kind == Kind.COME_BACK ? comeBackNotice(account.get(), m, now)
                            : wishNotice(account.get(), m, now));
                }
            }
            boolean first = kind != Kind.THANK_YOU && !store.noticed(m.phone());
            if (!templates.ready(kind, first)) {
                return Decision.skip("NOT_SET_UP");
            }
            List<String> values = params;
            if (kind == Kind.THANK_YOU) {
                // Its template names the salon and its code (clozest.in/?from=<code> is in the template's text)
                values = List.of(params.get(0), Long.toString(salon.orElseThrow().code()));
            }
            if (first) {
                // A1: the first message names where the salon is on Clozest and our walk-in privacy notice
                values = new java.util.ArrayList<>(values);
                values.add("clozest.in/?from=" + salon.orElseThrow().code());   // there (checked above): never 0
                values.add("clozest.in/privacy?lang=" + language + "#walk-in");
                values = List.copyOf(values);
            }
            if (!store.takeOne(m.shopId(), month, plans.cap(m.shopId()))) {
                return Decision.skip("CAP");
            }
            if (store.sentIn(m.shopId(), month) >= plans.cap(m.shopId())) {
                // This one used the month up: the salon's waiting kept-time reminders won't go, so its day screens
                // drop their reminder lines
                store.touchWaitingReminders(m.shopId(), null);
            }
            return new Decision("SEND", null, kind, first, language, month, null, values);
        }
        boolean first = !store.noticed(m.phone());
        if (!templates.ready(kind, first)) {
            return Decision.skip("NOT_SET_UP");
        }
        return new Decision("SEND", null, kind, first, language, null, null, m.params());
    }

    /** An app customer's birthday wish from a salon they visited (BirthdayJob): in the app, in the day's order. */
    private Decision appWish(Message m, Instant now, SalonFeatures.Cache plans) {
        Optional<WalkInWhatsAppStore.Salon> salon = store.salon(m.shopId());
        if (salon.isEmpty() || !salon.get().live()) {
            return Decision.skip("SALON_NOT_LIVE");
        }
        if (!plans.plan(m.shopId()).includes(SalonPlan.GROW)) {
            return Decision.skip("PLAN");
        }
        Optional<UUID> account = store.accountOf(m.phone());
        if (account.isEmpty()) {
            return Decision.skip("NO_ACCOUNT");   // deleted, or its number changed, since it was queued
        }
        Decision timing = wishTiming(m, now);
        return timing != null ? timing : Decision.inApp(wishNotice(account.get(), m, now));
    }

    /**
     * When a birthday wish may go: on its own day only, no earlier than its salon opens that day nor 08:00 India time,
     * before 21:00, and not from a salon closed that day; then in the day's order (see {@link #turn}). Null: now.
     */
    private Decision wishTiming(Message m, Instant now) {
        LocalDate today = indiaDay(now);
        if (!today.equals(LocalDate.ofInstant(m.createdAt(), SalonTime.ZONE)) || !LocalTime.ofInstant(now,
                SalonTime.ZONE).isBefore(UNTIL)) {
            return Decision.skip("LATE");   // a wish is for its day only
        }
        Integer opens = store.opensAt(m.shopId(), today);
        if (opens == null) {
            return Decision.skip("SALON_CLOSED");   // no wish from a salon closed on the day
        }
        Instant from = startOf(today, opens);
        if (now.isBefore(from)) {
            return Decision.waitUntil(from, "OPENS");
        }
        return turn(m, WISHES, now, true);
    }

    /**
     * When a come-back reminder may go: no earlier than its salon opens that day nor 08:00 India time, before 21:00, on
     * a day the salon is open; else at the start of its next open day (looked for in the coming week, then again a day
     * later). Null: now.
     */
    private Decision comeBackWindow(UUID shopId, Instant now) {
        LocalDate today = indiaDay(now);
        Integer opens = store.opensAt(shopId, today);
        if (opens != null && LocalTime.ofInstant(now, SalonTime.ZONE).isBefore(UNTIL)) {
            Instant from = startOf(today, opens);
            return now.isBefore(from) ? Decision.waitUntil(from, "OPENS") : null;
        }
        return Decision.waitUntil(nextOpening(shopId, today), "OPENS");
    }

    /** The start of the salon's next open day after {@code day}: its opening, or 08:00 if it opens earlier. */
    private Instant nextOpening(UUID shopId, LocalDate day) {
        for (int i = 1; i <= 7; i++) {
            Integer opens = store.opensAt(shopId, day.plusDays(i));
            if (opens != null) {
                return startOf(day.plusDays(i), opens);
            }
        }
        return day.plusDays(1).atTime(EARLIEST).atZone(SalonTime.ZONE).toInstant();   // no hours this week: look again
    }

    /** The later of the salon's opening ({@code opens}: minutes) and 08:00, on this India day. */
    private static Instant startOf(LocalDate day, int opens) {
        LocalTime open = LocalTime.MIN.plusMinutes(opens);
        return day.atTime(open.isBefore(EARLIEST) ? EARLIEST : open).atZone(SalonTime.ZONE).toInstant();
    }

    /**
     * Several salons' messages of one kind to the same person on one day go {@code gap} apart, the salon they visited
     * last first (ties: the one queued first). Under the person's lock. Null: this one may go now. Else it waits: for a
     * salon ahead of it that is due, or for the gap after the last one sent today. Wishes: the same salon wishes once a
     * day (an app customer who is also its walk-in), past the day's most the salons visited longest ago are left out,
     * and a gap that runs past 21:00 leaves it out too. Come-back reminders: past the day's most, or the gap past 21:00,
     * they move to the next open day.
     */
    private Decision turn(Message m, List<String> kinds, Instant now, boolean wish) {
        store.lockPerson(m.phone());
        LocalDate today = indiaDay(now);
        Instant dayStart = dayStart(now);
        List<WalkInWhatsAppStore.Turn> turns = store.turns(m.phone(), kinds, wish ? dayStart
                : now.minus(COME_BACK_DROP));
        // Today's: wishes queued today; come-backs sent today, or due and waiting
        List<WalkInWhatsAppStore.Turn> todays = turns.stream().filter(t -> t.id().equals(m.id())
                || (t.doneAt() != null ? !t.doneAt().isBefore(dayStart) : wish || dueNow(t, m, now))).toList();
        if (wish && todays.stream().anyMatch(t -> !t.id().equals(m.id()) && t.doneAt() != null
                && t.shopId().equals(m.shopId()))) {
            return Decision.skip("SAME_SALON");
        }
        java.util.Map<UUID, Instant> visits = store.latestVisits(m.phone(), store.accountOf(m.phone()).orElse(null),
                todays.stream().map(WalkInWhatsAppStore.Turn::shopId).collect(java.util.stream.Collectors.toSet()));
        java.util.Comparator<WalkInWhatsAppStore.Turn> order = java.util.Comparator
                .comparing((WalkInWhatsAppStore.Turn t) -> visits.getOrDefault(t.shopId(), Instant.EPOCH),
                        java.util.Comparator.reverseOrder())
                .thenComparing(WalkInWhatsAppStore.Turn::createdAt).thenComparing(WalkInWhatsAppStore.Turn::id);
        List<UUID> salons = todays.stream().sorted(order).map(WalkInWhatsAppStore.Turn::shopId).distinct().toList();
        int place = salons.indexOf(m.shopId());
        if (place >= (wish ? wishesADay : comeBacksADay)) {
            return wish ? Decision.skip("TOO_MANY_TODAY") : Decision.waitUntil(nextOpening(m.shopId(), today), "TOMORROW");
        }
        Instant last = todays.stream().map(WalkInWhatsAppStore.Turn::doneAt).filter(java.util.Objects::nonNull)
                .max(Instant::compareTo).orElse(null);
        Instant after = last == null ? now : last.plus(gap);
        if (!after.isBefore(today.atTime(UNTIL).atZone(SalonTime.ZONE).toInstant())) {
            return wish ? Decision.skip("LATE") : Decision.waitUntil(nextOpening(m.shopId(), today), "TOMORROW");
        }
        boolean ahead = todays.stream().filter(t -> t.doneAt() == null && !t.id().equals(m.id())
                && dueNow(t, m, now) && salons.indexOf(t.shopId()) < place).findAny().isPresent();
        if (ahead) {
            return Decision.waitUntil(after.isAfter(now.plus(AFTER_ANOTHER)) ? after : now.plus(AFTER_ANOTHER), "TURN");
        }
        return after.isAfter(now) ? Decision.waitUntil(after, "GAP") : null;
    }

    /** Whether a turn waits and is due by now (this one, claimed, is). */
    private static boolean dueNow(WalkInWhatsAppStore.Turn t, Message m, Instant now) {
        return t.id().equals(m.id()) || t.dueBy(now);
    }

    private in.apnidukan.common.notify.Notifications.Notice comeBackNotice(UUID account, Message m, Instant now) {
        String services = m.params().isEmpty() ? "" : m.params().get(0);
        String salon = m.params().size() < 2 ? "" : m.params().get(1);
        long days = appointments.find(m.refId()).map(a -> java.time.temporal.ChronoUnit.DAYS.between(
                LocalDate.ofInstant(a.endsAt(), SalonTime.ZONE), indiaDay(now))).orElse(0L);
        return new in.apnidukan.common.notify.Notifications.Notice(account, VisitFollowUpJob.COME_BACK_TYPE, m.refId(), now,
                "Time for your next " + services + "?", "It's been " + VisitFollowUpJob.ago(days) + " since your " + services
                        + " at " + salon + ". Book your next visit in a few taps.", "/salons/" + m.shopId(),
                java.util.Map.of())
                .in(VisitFollowUpJob.COME_BACK_TYPE, java.util.Map.of("services",
                        VisitFollowUpJob.servicesValue(List.of(services)), "ago", VisitFollowUpJob.agoValue(days),
                        "salon", salon));
    }

    private in.apnidukan.common.notify.Notifications.Notice wishNotice(UUID account, Message m, Instant now) {
        String salon = m.params().isEmpty() ? "" : m.params().get(m.params().size() - 1);
        return new in.apnidukan.common.notify.Notifications.Notice(account, BirthdayJob.APP_TYPE, m.shopId(), now,
                "Happy birthday!", "Wishes from " + salon + ", on Clozest.", "/salons/" + m.shopId(), java.util.Map.of())
                .in(BirthdayJob.APP_TYPE, java.util.Map.of("salon", salon));
    }

    /** A thank-you's hours: 10:00 to 21:00 India time. */
    static boolean thanksHours(Instant now) {
        LocalTime t = LocalTime.ofInstant(now, SalonTime.ZONE);
        return !t.isBefore(THANKS_FROM) && t.isBefore(UNTIL);
    }

    /**
     * This month's count and cap for the salon (Subscription's line; India time).
     * @param live WhatsApp is set up (Deepak 3): false, the line says messages aren't on yet, never that they go
     */
    public record MonthView(int used, int cap, LocalDate month, boolean live) {
    }

    public MonthView month(UUID shopId) {
        LocalDate month = LocalDate.ofInstant(clock.instant(), SalonTime.ZONE).withDayOfMonth(1);
        return new MonthView(store.sentIn(shopId, month), features.cap(shopId), month, live());
    }

    static boolean sendingHours(Instant now) {
        LocalTime t = LocalTime.ofInstant(now, SalonTime.ZONE);
        return !t.isBefore(FROM) && t.isBefore(UNTIL);
    }

    /** 10:00 India time on the next day that is still to come. */
    static Instant nextMorning(Instant now) {
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        LocalDate day = LocalTime.ofInstant(now, SalonTime.ZONE).isBefore(LocalTime.of(10, 0)) ? today
                : today.plusDays(1);
        return day.atTime(10, 0).atZone(SalonTime.ZONE).toInstant();
    }
}

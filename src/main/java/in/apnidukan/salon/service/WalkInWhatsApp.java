package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.WhatsAppOptOuts;
import in.apnidukan.common.context.WhatsAppReplies;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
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
 * (one list for every salon), the salon's plan has WhatsApp and its monthly cap isn't used up (Grow 150, Pro 300; the
 * trial has Grow's: counted under the month row's lock, so two servers never pass it together), the salon's yes for
 * the number is still there and its words cover the message (the first words cover reminders only: M2), and for T1
 * that the kept time is still the same. No SMS instead, ever (M7). Not set up yet (no provider or no template
 * named: WhatsAppTemplates.ready): nothing is sent, the message is marked NOT_SET_UP, and nothing else changes (app
 * customers get their app notifications as always). The first message to a number takes its template's form with the
 * notice line (Pooja's W4).
 */
@Component
public class WalkInWhatsApp implements WhatsAppReplies {

    private static final Logger log = LoggerFactory.getLogger(WalkInWhatsApp.class);

    /** A kept time is reminded about this long before it... */
    static final Duration REMIND_BEFORE = Duration.ofHours(1);
    /** ...only if it was kept more than this far ahead (as bookings: SalonNotices). */
    static final Duration REMIND_IF_AHEAD = Duration.ofMinutes(75);
    /** Come-back and birthday messages go only in these hours (India time). */
    static final LocalTime FROM = LocalTime.of(9, 0);
    static final LocalTime UNTIL = LocalTime.of(21, 0);
    /** A claimed message not finished within this (its server stopped) is taken again. */
    static final Duration CLAIM = Duration.ofMinutes(10);
    /** Tries before a message the provider keeps refusing for now is given up. */
    static final int MAX_TRIES = 5;
    static final int BATCH = 50;
    private static final Duration MAX_ROUND = Duration.ofMinutes(5);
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

    public WalkInWhatsApp(WalkInWhatsAppStore store, CustomerStore customers, BirthdayStore birthdays,
                          AppointmentStore appointments, SalonFeatures features, ShopDirectory shops,
                          WhatsAppTemplates templates, WhatsAppOptOuts optOuts, JobLeases leases, LongStatements statements, PlatformTransactionManager transactions,
                          Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs) {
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
    }

    // ---------- queueing (in the caller's transaction) ----------

    /**
     * A walk-in kept for later today with a number that said yes: its T1 reminder an hour before, if it was kept more
     * than 75 minutes ahead. Returns when it is due to go (W07's line), or null when none is queued. Whether it really
     * goes is decided then (the cap, STOP, the plan, the time unchanged).
     */
    public Instant queueKeptTime(Appointment walkIn, String phone, String salonName, String barberName,
                                 String language, Instant now) {
        if (walkIn.status() != AppointmentStatus.CONFIRMED
                || !walkIn.startsAt().isAfter(now.plus(REMIND_IF_AHEAD))
                || optOuts.stopped(phone) || capUsedUp(walkIn.shopId(), features.plan(walkIn.shopId()), now)
                || !customers.completedWalkIn(walkIn.shopId(), phone)) {
            return null;   // it wouldn't go: nothing is queued and the screen shows no reminder line
        }
        Instant at = walkIn.startsAt().minus(REMIND_BEFORE);
        store.queue(UUID.randomUUID(), walkIn.shopId(), phone, "REMINDER", walkIn.id(), language,
                List.of(salonName, TWELVE_HOUR.format(walkIn.startsAt()), barberName), at, now);
        return at;
    }

    /**
     * When each of these walk-ins' reminder is due to go, by walk-in: only one that would go as things are now (the
     * number hasn't sent STOP, the salon's yes is still there, its plan has WhatsApp and this month's messages aren't
     * used up), so the screen never promises a reminder that won't come. It is checked again when it goes.
     */
    public java.util.Map<UUID, Instant> remindersFor(java.util.Collection<UUID> walkInIds) {
        java.util.Map<UUID, Instant> out = new java.util.HashMap<>();
        Instant now = clock.instant();
        SalonFeatures.Cache plans = features.cache();
        java.util.Map<UUID, Boolean> capLeft = new java.util.HashMap<>();
        for (WalkInWhatsAppStore.Waiting w : store.remindersFor(walkInIds)) {
            SalonPlan plan = plans.plan(w.shopId());
            boolean left = capLeft.computeIfAbsent(w.shopId(), shop -> !capUsedUp(shop, plan, now));
            if (left && plan.includes(SalonPlan.GROW) && !optOuts.stopped(w.phone())
                    && customers.whatsAppYesOf(w.shopId(), w.phone()).isPresent()
                    && customers.completedWalkIn(w.shopId(), w.phone())) {
                out.put(w.walkInId(), w.sendAt());
            }
        }
        return out;
    }

    /** Whether the salon's messages for this month (India time) are used up: always on Start (a cap of 0). */
    private boolean capUsedUp(UUID shopId, SalonPlan plan, Instant now) {
        LocalDate month = LocalDate.ofInstant(now, SalonTime.ZONE).withDayOfMonth(1);
        return store.sentIn(shopId, month) >= SalonFeatures.cap(plan);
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
    public void stopped(String phone, Instant at) {
        Instant now = clock.instant();
        store.touchWaitingReminders(null, phone);   // the day screens drop those reminder lines
        int cancelled = store.cancelForPhone(phone, now);
        int gone = birthdays.deleteForPhone(phone);   // M4: a STOP deletes the number's birthdays
        log.info("A number replied STOP: {} waiting WhatsApp messages cancelled, {} birthdays deleted", cancelled,
                gone);
    }

    @Override
    public void started(String phone, Instant at) {
        Instant now = clock.instant();
        // T4: "You'll get WhatsApp messages from Clozest again", once per START that ended a STOP
        store.queue(UUID.randomUUID(), null, phone, "STARTED", null, "en", List.of(), now, now);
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
        if (sendingHours(now)) {
            int taken;
            do {
                taken = statements.run(() -> queueComeBacks(now, plans));
            } while (taken == BATCH);
        }
        int sent = 0;
        List<Message> due;
        do {
            due = statements.run(() -> store.claimDue(now, now.minus(CLAIM), BATCH));
            for (Message m : due) {
                sent += send(m, now, plans) ? 1 : 0;
            }
        } while (due.size() == BATCH);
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
                    yes.get().language(), List.of(VisitFollowUpJob.services(f.serviceNames()), salon), now, now);
        }
        return taken.size();
    }

    /** What happened to a message, decided in its own transaction just before it goes. */
    private record Decision(String status, String reason, Kind kind, boolean first, String language,
                            LocalDate month, Instant retryAt) {

        static Decision skip(String reason) {
            return new Decision("SKIPPED", reason, null, false, null, null, null);
        }
    }

    /** Checks one claimed message and sends it (the provider asked outside any transaction). True when it went. */
    private boolean send(Message m, Instant now, SalonFeatures.Cache plans) {
        Decision d = transactions.execute(s -> decide(m, now, plans));
        if (d == null) {
            return false;
        }
        if (d.retryAt() != null) {
            transactions.executeWithoutResult(s -> store.retryAt(m.id(), d.retryAt(), d.reason(), now));
            return false;
        }
        if (!"SEND".equals(d.status())) {
            transactions.executeWithoutResult(s -> store.finish(m.id(), d.status(), d.reason(), null, now));
            return false;
        }
        try {
            String id = templates.send(m.phone(), d.kind(), d.first(), d.language(), m.params());
            transactions.executeWithoutResult(s -> {
                store.finish(m.id(), "SENT", null, id, now);
                if (d.first()) {
                    store.markNoticed(m.phone(), now);
                }
            });
            return true;
        } catch (WhatsAppTemplates.Failed e) {
            transactions.executeWithoutResult(s -> {
                if (m.shopId() != null && d.month() != null) {
                    store.giveBack(m.shopId(), d.month());   // it didn't go: not counted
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
        if (optOuts.stopped(m.phone())) {
            return Decision.skip("STOPPED");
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
            if (!customers.completedWalkIn(m.shopId(), m.phone())) {
                // Only a number that really came (a completed walk-in at this salon) gets messages (Nikhil's F2)
                return Decision.skip("NO_VISIT");
            }
            language = yes.get().language();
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
                }
                case "COME_BACK" -> {
                    if (!sendingHours(now)) {
                        return new Decision("WAIT", "HOURS", null, false, null, null, nextMorning(now));
                    }
                    kind = Kind.COME_BACK;
                }
                case "BIRTHDAY" -> {
                    if (!yes.get().birthdays()) {
                        return Decision.skip("OLD_WORDS");   // the first words cover reminders only (M2)
                    }
                    boolean sameDay = LocalDate.ofInstant(now, SalonTime.ZONE)
                            .equals(LocalDate.ofInstant(m.sendAt(), SalonTime.ZONE));
                    if (!sameDay || !sendingHours(now)) {
                        return Decision.skip("LATE");   // a wish is for its day only
                    }
                    kind = m.params().size() == 1 ? Kind.BIRTHDAY_NO_NAME : Kind.BIRTHDAY;
                }
                default -> {
                    return Decision.skip("UNKNOWN");
                }
            }
            boolean first = !store.noticed(m.phone());
            if (!templates.ready(kind, first)) {
                return Decision.skip("NOT_SET_UP");
            }
            LocalDate month = LocalDate.ofInstant(now, SalonTime.ZONE).withDayOfMonth(1);
            if (!store.takeOne(m.shopId(), month, SalonFeatures.cap(plan))) {
                return Decision.skip("CAP");
            }
            if (store.sentIn(m.shopId(), month) >= SalonFeatures.cap(plan)) {
                // This one used the month up: the salon's waiting kept-time reminders won't go, so its day screens
                // drop their reminder lines
                store.touchWaitingReminders(m.shopId(), null);
            }
            return new Decision("SEND", null, kind, first, language, month, null);
        }
        boolean first = !store.noticed(m.phone());
        if (!templates.ready(kind, first)) {
            return Decision.skip("NOT_SET_UP");
        }
        return new Decision("SEND", null, kind, first, language, null, null);
    }

    /** This month's count and cap for the salon (Subscription's line; India time). */
    public record MonthView(int used, int cap, LocalDate month) {
    }

    public MonthView month(UUID shopId) {
        LocalDate month = LocalDate.ofInstant(clock.instant(), SalonTime.ZONE).withDayOfMonth(1);
        return new MonthView(store.sentIn(shopId, month), SalonFeatures.cap(features.plan(shopId)), month);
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

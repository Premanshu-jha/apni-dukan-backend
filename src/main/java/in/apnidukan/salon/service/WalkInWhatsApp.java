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
 * The walk-in message queue (whatsapp_messages). Since 21 Dec 2026 the only WhatsApp message to walk-ins is the
 * thank-you (THANK_YOU): one, from the one Clozest number, paid by Clozest, on every plan, to a walk-in who said yes under
 * the current words, when their services end (the planned end, or the day screen's Finish if earlier), between 10:00
 * and 21:00 India time, once per person and salon ever, and never to a number with a Clozest account. The same queue
 * orders the in-app messages to app customers (Grow and Pro): a walk-in's come-back reminder to the account their number
 * has (COME_BACK) and an app customer's birthday wish (APP_WISH, BirthdayJob). One person's come-backs and wishes from
 * several salons go two hours apart (a setting), the salon visited last first, each no earlier than its salon opens
 * that day nor 08:00, and none from a salon closed that day (see {@link #turn}). A WhatsApp STOP stops WhatsApp only.
 * Every message is checked again just before it goes; STARTED and STOPPED answer START and STOP. Not set up yet (no
 * provider or no template named: WhatsAppTemplates.ready): no thank-you goes (NOT_SET_UP).
 *
 * <p>Through MSG91 (round 2026-12, api.md part 3): at most WHATSAPP_DAILY_PEOPLE different people in any 24 hours, all
 * salons together ({@link #countPerson}), counted under one lock in the transaction that marks the message as being asked,
 * which ends before MSG91 is called; salons take turns, one message each a round ({@link #runOnce}); our team's one stop
 * ({@link WhatsAppPauses}) holds every WhatsApp message with its date; and MSG91's delivery reports are recorded on each
 * message, forward only ({@link #delivery}), with an alert when thank-yous went but no report came for 6 hours.
 */
@Component
public class WalkInWhatsApp implements WhatsAppReplies, in.apnidukan.common.context.WalkInWhatsAppLive,
        in.apnidukan.common.context.WhatsAppDeliveries {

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
    /** The messages one person's day is ordered by: come-back reminders and birthday wishes, both in the app. */
    private static final List<String> SHARED = List.of("COME_BACK", "APP_WISH");
    /** A kept walk-in's thank-you is looked at again this soon while it hasn't started (or been marked missed). */
    static final Duration NOT_STARTED_LOOK_AGAIN = Duration.ofMinutes(5);
    /** A held salon's thank-you is looked at again this soon (released, or dropped by its 3 days). */
    static final Duration HELD_LOOK_AGAIN = Duration.ofMinutes(30);
    /** The window Meta counts different people in. */
    static final Duration DAY = Duration.ofHours(24);
    /** A thank-you that went without any delivery report for this long is an alert (the webhook or MSG91 is down). */
    static final Duration REPORT_WITHIN = Duration.ofHours(6);
    /**
     * The hourly check looks at thank-yous that went 6 to 7 hours ago: each one missing its report is alerted about once
     * (older ones were, in an earlier hour).
     */
    static final Duration REPORT_LOOKS_BACK = Duration.ofHours(7);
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
    /** The salons' own lines in their in-app messages, read when each goes. */
    private final in.apnidukan.salon.repo.SalonMessageLineStore lines;
    /** The salons' own cards, which go with those messages in the line's place. */
    private final SalonOwnCards cards;
    /** Between two salons' come-back reminders, or birthday wishes, to the same person on one day. */
    private final Duration gap;
    /** Birthday wishes to one person in a day at most; the salons visited longest ago are left out. */
    private final int wishesADay;
    /** Come-back reminders to one person in a day at most; the others move to the next day. */
    private final int comeBacksADay;
    /** Different people WhatsApp messages may go to in any 24 hours, all salons together (WHATSAPP_DAILY_PEOPLE). */
    private final int dailyPeople;
    /** New WhatsApp yeses at one salon in one India day past which its thank-yous are held (WHATSAPP_YESES_A_DAY). */
    private final int yesesADay;
    /** Whether payments are live (only then is a salon hidden for not paying). */
    private final in.apnidukan.common.context.PaymentsReady payments;
    private final in.apnidukan.common.notify.SecurityAlerts alerts;
    /** The salon's name as our team last approved it: the only one that goes outside the app. */
    private final in.apnidukan.common.context.ApprovedShopNames approvedNames;

    public WalkInWhatsApp(WalkInWhatsAppStore store, CustomerStore customers, BirthdayStore birthdays,
                          AppointmentStore appointments, SalonFeatures features, ShopDirectory shops,
                          WhatsAppTemplates templates, WhatsAppOptOuts optOuts, JobLeases leases, LongStatements statements, PlatformTransactionManager transactions,
                          Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs,
                          in.apnidukan.common.notify.Notifications notifications,
                          @Value("${app.whatsapp.walk-in.gap-hours:2}") long gapHours,
                          @Value("${app.whatsapp.walk-in.wishes-a-day:6}") int wishesADay,
                          @Value("${app.whatsapp.walk-in.come-backs-a-day:6}") int comeBacksADay,
                          in.apnidukan.salon.repo.SalonMessageLineStore lines,
                          @Value("${app.whatsapp.daily-people:250}") int dailyPeople,
                          in.apnidukan.common.notify.SecurityAlerts alerts,
                          in.apnidukan.common.context.ApprovedShopNames approvedNames,
                          @Value("${app.whatsapp.yeses-a-day:50}") int yesesADay,
                          in.apnidukan.common.context.PaymentsReady payments, SalonOwnCards cards) {
        this.cards = cards;
        this.payments = payments;
        if (yesesADay < 1) {
            throw new IllegalArgumentException("WHATSAPP_YESES_A_DAY must be at least 1");
        }
        this.yesesADay = yesesADay;
        this.approvedNames = approvedNames;
        // Checked before anything is kept (a constructor that throws later leaves a half-built object: SpotBugs CT)
        if (gapHours < 1 || gapHours > 6 || wishesADay < 1 || comeBacksADay < 1) {
            throw new IllegalArgumentException("app.whatsapp.walk-in: gap-hours 1 to 6, and at least 1 a day");
        }
        if (dailyPeople < 1 || dailyPeople > 100_000) {
            throw new IllegalArgumentException("WHATSAPP_DAILY_PEOPLE must be 1 to 100000");
        }
        this.dailyPeople = dailyPeople;
        this.alerts = alerts;
        this.lines = lines;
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
        this.gap = Duration.ofHours(gapHours);
        this.wishesADay = wishesADay;
        this.comeBacksADay = comeBacksADay;
    }

    /**
     * Deepak 3: the provider is set up and the thank-you's template is named (application.properties'
     * app.whatsapp.walk-in.templates). Until then nothing promises a WhatsApp message: the tick isn't offered.
     */
    @Override
    public boolean live() {
        return templates.ready(Kind.THANK_YOU, false);
    }

    // ---------- queueing (in the caller's transaction) ----------

    /**
     * When each of these walk-ins' WhatsApp reminder is due: none any more (the kept time's reminder went on 21 Dec 2026;
     * only the thank-you goes on WhatsApp). Kept so the day screens' line stays empty for older apps.
     */
    public java.util.Map<UUID, Instant> remindersFor(java.util.Collection<UUID> walkInIds) {
        return java.util.Map.of();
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
        // Salons take turns: one message each a round, the one that waited longest first (the oldest due); a round ends
        // when every salon with something due has had its turn
        java.util.Set<UUID> served = new java.util.HashSet<>();
        while (System.nanoTime() - stopAt < 0) {
            // S1: one at a time, each claimed at its own moment, so a claim covers one provider call
            Instant claimedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
            boolean paused = statements.run(store::paused);
            List<UUID> turnTaken = List.copyOf(served);
            List<Message> due = statements.run(() -> store.claimDue(claimedAt, PER_CLAIM, turnTaken, paused));
            if (due.isEmpty()) {
                if (served.isEmpty()) {
                    break;
                }
                served.clear();   // the next round
                continue;
            }
            for (Message m : due) {
                if (m.shopId() != null) {
                    served.add(m.shopId());
                }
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
                continue;   // gone, came again, nothing to come back for, or not on its plan
            }
            // In the app only (21 Dec 2026): a number without a Clozest account gets none; nor one whose account has
            // come-back reminders off, was made after the walk-in or works in that salon (the rating's guards; Sneha's
            // H1). Checked again when it goes
            Optional<UUID> account = store.comeBackAccount(f.shopId(), f.phone());
            if (account.isEmpty()) {
                continue;
            }
            String language = Optional.ofNullable(store.accountLanguage(account.get())).orElse("en");
            String salon = approvedNames.approvedName(f.shopId())
                    .or(() -> shops.find(f.shopId()).map(ShopDirectory.ShopCard::name)).orElse("");
            store.queue(UUID.randomUUID(), f.shopId(), f.phone(), "COME_BACK", f.appointmentId(), language,
                    List.of(VisitFollowUpJob.services(f.serviceNames(), Language.orEnglish(language)), salon), now, now);
        }
        return taken.size();
    }

    /**
     * What happened to a message, decided in its own transaction just before it goes.
     * @param values the template's values (the first message's two links added: A1); null for the STOP reply
     */
    private record Decision(String status, String reason, Kind kind, boolean first, String language,
                            LocalDate month, Instant retryAt, List<String> values,
                            in.apnidukan.common.notify.Notifications.Notice notice,
                            in.apnidukan.salon.repo.CardSendStore.Outgoing card) {

        Decision(String status, String reason, Kind kind, boolean first, String language, LocalDate month,
                 Instant retryAt, List<String> values) {
            this(status, reason, kind, first, language, month, retryAt, values, null, null);
        }

        static Decision skip(String reason) {
            return new Decision("SKIPPED", reason, null, false, null, null, null, null);
        }

        static Decision waitUntil(Instant at, String reason) {
            return new Decision("WAIT", reason, null, false, null, null, at, null);
        }

        /**
         * In the person's Clozest app instead (their number has an account): no WhatsApp, no month's message taken.
         * @param card the salon's own card going with it; null for none
         */
        static Decision inApp(in.apnidukan.common.notify.Notifications.Notice notice,
                              in.apnidukan.salon.repo.CardSendStore.Outgoing card) {
            return new Decision("IN_APP", null, null, false, null, null, null, null, notice, card);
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
                    if (d.card() != null) {
                        cards.sent(d.card(), d.notice().userId(), now);
                    }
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
                    : templates.send(m.phone(), d.kind(), d.first(), d.language(), d.values(), m.id());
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
                store.giveBackPerson(m.id(), m.phone());   // and the day's person, if this message counted one
                if ("THANK_YOU".equals(m.kind()) && m.shopId() != null) {
                    store.unmarkThanked(m.shopId(), m.phone());   // it didn't go: it may go once later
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
        // Our team's one stop: a WhatsApp message claimed just before it waits again, its date unchanged
        if (!"APP_WISH".equals(m.kind()) && !"COME_BACK".equals(m.kind()) && store.paused()) {
            return Decision.waitUntil(m.sendAt(), "PAUSED");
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
        // In the app only, to app customers: a WhatsApp STOP doesn't touch them
        if ("APP_WISH".equals(m.kind())) {
            return appWish(m, now, plans);
        }
        if ("COME_BACK".equals(m.kind())) {
            return comeBack(m, now, plans);
        }
        if (!"THANK_YOU".equals(m.kind()) && !"STARTED".equals(m.kind())) {
            return Decision.skip("RETIRED");   // the kept time's reminder and the walk-in birthday: gone on 21 Dec 2026
        }
        // The STOP check first, before anything else (S2: a STOP after the claim still stops it)
        if (optOuts.stopped(m.phone())) {
            return Decision.skip("STOPPED");
        }
        if ("STARTED".equals(m.kind())) {
            boolean first = !store.noticed(m.phone());
            return templates.ready(Kind.STARTED, first)
                    ? new Decision("SEND", null, Kind.STARTED, first, m.language(), null, null, m.params())
                    : Decision.skip("NOT_SET_UP");
        }
        // A salon's message whose salon row is gone is skipped, never sent: it would name no salon (Rahul's review of
        // #122). N2: nor does a salon suspended, sent back for a check or closed since it was queued
        Optional<WalkInWhatsAppStore.Salon> salon = store.salon(m.shopId());
        if (salon.isEmpty()) {
            return Decision.skip("NO_SALON");
        }
        if (!salon.get().live()) {
            return Decision.skip("SALON_NOT_LIVE");
        }
        // Hidden for not paying (Neha's N2): customers can't find or book it, so nothing is sent in its name
        if (payments.ready() && store.hiddenUnpaid(m.shopId(), now)) {
            return Decision.skip("UNPAID");
        }
        // The thank-you, on every plan (it brings walk-ins into the app)
        Optional<CustomerStore.WhatsAppYes> yes = customers.whatsAppYesOf(m.shopId(), m.phone());
        if (yes.isEmpty()) {
            return Decision.skip("NO_YES");
        }
        if (!yes.get().thankYou()) {
            return Decision.skip("OLD_WORDS");
        }
        // A number with an account gets none (its account is asked "How was your visit?" instead: VisitFollowUpJob)
        if (store.accountOf(m.phone()).isPresent()) {
            return Decision.skip("HAS_APP");
        }
        Optional<Appointment> a = appointments.find(m.refId());
        if (a.isEmpty() || a.get().status() == AppointmentStatus.NO_SHOW
                || a.get().status() == AppointmentStatus.CANCELLED_BY_SALON
                || a.get().status() == AppointmentStatus.CANCELLED_BY_CUSTOMER
                || a.get().status() == AppointmentStatus.REMOVED) {
            return Decision.skip("CHANGED");   // cancelled or missed by then; still in the chair, it goes
        }
        if (now.isAfter(m.createdAt().plus(THANKS_DROP))) {
            return Decision.skip("TOO_LATE");
        }
        if (a.get().status() == AppointmentStatus.CONFIRMED) {
            // A kept walk-in not started yet (Siddharth's L6): only a visit in the chair or done is thanked; it waits
            return Decision.waitUntil(now.plus(NOT_STARTED_LOOK_AGAIN), "NOT_STARTED");
        }
        if (!thanksHours(now)) {
            return Decision.waitUntil(nextMorning(now), "HOURS");
        }
        store.lockPerson(m.phone());
        if (store.thanked(m.shopId(), m.phone(), m.id())) {
            return Decision.skip("ALREADY_THANKED");   // once per person and salon, ever
        }
        Decision held = brake(m.shopId(), now, m.createdAt());
        if (held != null) {
            return held;
        }
        if (!templates.ready(Kind.THANK_YOU, false)) {
            return Decision.skip("NOT_SET_UP");
        }
        // Its template names the salon by its APPROVED name (a rename waiting for its check never goes out; Sneha's H2)
        // and its link (clozest.in/?from=<link code>, read now: never kept with the message), and carries the notice line and STOP
        String name = approvedNames.approvedName(m.shopId()).orElse(m.params().isEmpty() ? "" : m.params().get(0));
        if (badValue(name)) {
            return Decision.skip("BAD_VALUE");
        }
        List<String> values = List.of(name, salon.get().from());
        // The day's different people, all salons together: the last check, so a message that won't go takes no room
        Decision full = countPerson(m, now);
        if (full != null) {
            return full;
        }
        // Counted for the salon's month (the Subscription line), with no limit since 21 Dec 2026; a clear refusal gives
        // it back
        LocalDate month = indiaDay(now).withDayOfMonth(1);
        store.takeOne(m.shopId(), month, Integer.MAX_VALUE);
        store.markThanked(m.shopId(), m.phone(), now);   // lasting: once per salon and number, ever
        return new Decision("SEND", null, Kind.THANK_YOU, false, yes.get().language(), month, null, values);
    }

    /**
     * A walk-in's come-back reminder, to the Clozest account their number has, in the app (Grow and Pro): at its salon's
     * opening on an open day, in the person's order for the day (see {@link #turn}); F3's count per salon and number
     * holds. Dropped 7 days after it was due.
     */
    private Decision comeBack(Message m, Instant now, SalonFeatures.Cache plans) {
        Optional<WalkInWhatsAppStore.Salon> salon = store.salon(m.shopId());
        if (salon.isEmpty() || !salon.get().live()) {
            return Decision.skip("SALON_NOT_LIVE");
        }
        if (!plans.plan(m.shopId()).includes(SalonPlan.GROW)) {
            return Decision.skip("PLAN");
        }
        if (now.isAfter(m.createdAt().plus(COME_BACK_DROP))) {
            return Decision.skip("TOO_LATE");
        }
        // An online customer's (its subject is a booking): that booking's account; a walk-in's: the number's account
        Optional<Appointment> visit = appointments.find(m.refId());
        Optional<UUID> account = visit.isPresent() && visit.get().isBooking() && visit.get().customerId() != null
                ? store.onlineComeBackAccount(visit.get().customerId(), m.shopId())
                : store.comeBackAccount(m.shopId(), m.phone());
        if (account.isEmpty()) {
            return Decision.skip("NO_APP");   // deleted, switched off, stopped or joined the salon since: no WhatsApp instead
        }
        Decision window = comeBackWindow(m.shopId(), now);
        if (window != null) {
            return window;
        }
        Decision turn = turn(m, now, false);
        if (turn != null) {
            return turn;
        }
        LocalDate month = LocalDate.ofInstant(now, SalonTime.ZONE).withDayOfMonth(1);
        if (store.sentToNumberSince(m.shopId(), m.phone(), dayStart(now)) >= PER_NUMBER_DAY
                || store.sentToNumberSince(m.shopId(), m.phone(), month.atStartOfDay(SalonTime.ZONE).toInstant())
                >= PER_NUMBER_MONTH) {
            return Decision.skip("LIMIT");
        }
        var card = cards.outgoing(m.shopId(), in.apnidukan.salon.domain.CardKind.NEXT_VISIT, plans.plan(m.shopId()))
                .orElse(null);
        return Decision.inApp(comeBackNotice(account.get(), m, now, card), card);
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
        Optional<UUID> account = store.wishAccount(m.shopId(), m.phone());
        if (account.isEmpty()) {
            // Deleted, its number changed, or this salon's messages stopped since it was queued: one reason for all, so
            // the row doesn't tell who stopped a salon
            return Decision.skip("NO_ACCOUNT");
        }
        Decision timing = wishTiming(m, now);
        if (timing != null) {
            return timing;
        }
        var card = cards.outgoing(m.shopId(), in.apnidukan.salon.domain.CardKind.BIRTHDAY, plans.plan(m.shopId()))
                .orElse(null);
        return Decision.inApp(wishNotice(account.get(), m, now, card), card);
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
        return turn(m, now, true);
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
     * A person's come-back reminders and birthday wishes from several salons on one day go {@code gap} apart, in one
     * order: the salon they visited last first (ties: the one queued first). Under the person's lock. Null: this one may
     * go now. Else it waits: for a message ahead of it that is due, or for the gap after the last one sent today. Wishes:
     * the same salon wishes once a day (an app customer who is also its walk-in), past the day's most the salons visited
     * longest ago are left out, and a gap that runs past 21:00 leaves it out too. Come-back reminders: past the day's
     * most, or the gap past 21:00, they move to their salon's next open day.
     */
    private Decision turn(Message m, Instant now, boolean wish) {
        store.lockPerson(m.phone());
        LocalDate today = indiaDay(now);
        Instant dayStart = dayStart(now);
        List<WalkInWhatsAppStore.Turn> turns = store.turns(m.phone(), SHARED, now.minus(COME_BACK_DROP));
        // Today's: sent today; wishes queued today; come-backs due and waiting
        List<WalkInWhatsAppStore.Turn> todays = turns.stream().filter(t -> t.id().equals(m.id())
                || (t.doneAt() != null ? !t.doneAt().isBefore(dayStart)
                : isWish(t.kind()) ? !t.createdAt().isBefore(dayStart) : t.dueBy(now))).toList();
        if (wish && todays.stream().anyMatch(t -> !t.id().equals(m.id()) && t.doneAt() != null && isWish(t.kind())
                && t.shopId().equals(m.shopId()))) {
            return Decision.skip("SAME_SALON");
        }
        java.util.Map<UUID, Instant> visits = store.latestVisits(m.phone(), store.accountOf(m.phone()).orElse(null),
                todays.stream().map(WalkInWhatsAppStore.Turn::shopId).collect(java.util.stream.Collectors.toSet()));
        java.util.Comparator<WalkInWhatsAppStore.Turn> order = java.util.Comparator
                .comparing((WalkInWhatsAppStore.Turn t) -> visits.getOrDefault(t.shopId(), Instant.EPOCH),
                        java.util.Comparator.reverseOrder())
                .thenComparing(WalkInWhatsAppStore.Turn::createdAt).thenComparing(WalkInWhatsAppStore.Turn::id);
        List<WalkInWhatsAppStore.Turn> ordered = todays.stream().sorted(order).toList();
        // The day's most counts this kind only: its salons, in the day's order
        List<UUID> sameKind = ordered.stream().filter(t -> isWish(t.kind()) == wish)
                .map(WalkInWhatsAppStore.Turn::shopId).distinct().toList();
        if (sameKind.indexOf(m.shopId()) >= (wish ? wishesADay : comeBacksADay)) {
            return wish ? Decision.skip("TOO_MANY_TODAY") : Decision.waitUntil(nextOpening(m.shopId(), today), "TOMORROW");
        }
        Instant last = todays.stream().map(WalkInWhatsAppStore.Turn::doneAt).filter(java.util.Objects::nonNull)
                .max(Instant::compareTo).orElse(null);
        Instant after = last == null ? now : last.plus(gap);
        if (!after.isBefore(today.atTime(UNTIL).atZone(SalonTime.ZONE).toInstant())) {
            return wish ? Decision.skip("LATE") : Decision.waitUntil(nextOpening(m.shopId(), today), "TOMORROW");
        }
        int place = ordered.indexOf(ordered.stream().filter(t -> t.id().equals(m.id())).findFirst().orElseThrow());
        boolean ahead = ordered.subList(0, place).stream().anyMatch(t -> t.doneAt() == null && t.dueBy(now));
        if (ahead) {
            return Decision.waitUntil(after.isAfter(now.plus(AFTER_ANOTHER)) ? after : now.plus(AFTER_ANOTHER), "TURN");
        }
        return after.isAfter(now) ? Decision.waitUntil(after, "GAP") : null;
    }

    private static boolean isWish(String kind) {
        return "APP_WISH".equals(kind);
    }

    /**
     * The salon's own line for this kind of message, as its texts' {line}. None beside a card: the card has its own words,
     * and the message reads complete without it (an app that doesn't know cards shows only the message).
     */
    private String line(UUID shopId, String kind, in.apnidukan.salon.repo.CardSendStore.Outgoing card) {
        String own = card != null ? null : lines.of(shopId).get(kind);
        // One saved before prices were refused doesn't go either
        return in.apnidukan.salon.domain.PriceWords.in(own) ? "" : VisitFollowUpJob.lineValue(own);
    }

    /** The app's page a message opens, with its card's id. */
    private static String page(String url, in.apnidukan.salon.repo.CardSendStore.Outgoing card) {
        return card == null ? url : in.apnidukan.common.context.MessageCards.inUrl(url, card.id());
    }

    private in.apnidukan.common.notify.Notifications.Notice comeBackNotice(UUID account, Message m, Instant now,
            in.apnidukan.salon.repo.CardSendStore.Outgoing card) {
        String services = m.params().isEmpty() ? "" : m.params().get(0);
        // The salon's APPROVED name at send time, like the thank-you (Sneha's re-check): a rename waiting for its check
        // never shows; the name queued with it only for a salon never approved
        String salon = approvedNames.approvedName(m.shopId())
                .orElse(m.params().size() < 2 ? "" : m.params().get(1));
        String line = line(m.shopId(), in.apnidukan.salon.repo.SalonMessageLineStore.COME_BACK, card);
        long days = appointments.find(m.refId()).map(a -> java.time.temporal.ChronoUnit.DAYS.between(
                LocalDate.ofInstant(a.endsAt(), SalonTime.ZONE), indiaDay(now))).orElse(0L);
        // An online customer's opens the salon with the services due chosen (their ids, queued with it), as it always did
        String ids = m.params().size() > 2 ? m.params().get(2) : "";
        String url = page("/salons/" + m.shopId() + (ids.matches("[0-9a-f,-]+") ? "?services=" + ids : ""), card);
        return new in.apnidukan.common.notify.Notifications.Notice(account, VisitFollowUpJob.COME_BACK_TYPE, m.refId(), now,
                "Time for your next " + services + "?", "It's been " + VisitFollowUpJob.ago(days) + " since your " + services
                        + " at " + salon + ". Book your next visit in a few taps." + line, url,
                java.util.Map.of())
                .in(VisitFollowUpJob.comeBackText(services.isBlank() ? List.of() : List.of(services)),
                        java.util.Map.of("services", VisitFollowUpJob.servicesValue(services.isBlank() ? List.of()
                                : List.of(services)), "ago", VisitFollowUpJob.agoValue(days),
                        "salon", salon, "line", line));
    }

    private in.apnidukan.common.notify.Notifications.Notice wishNotice(UUID account, Message m, Instant now,
            in.apnidukan.salon.repo.CardSendStore.Outgoing card) {
        String salon = approvedNames.approvedName(m.shopId())   // approved, as the come-back's
                .orElse(m.params().isEmpty() ? "" : m.params().get(m.params().size() - 1));
        String line = line(m.shopId(), in.apnidukan.salon.repo.SalonMessageLineStore.BIRTHDAY, card);
        return new in.apnidukan.common.notify.Notifications.Notice(account, BirthdayJob.APP_TYPE, m.shopId(), now,
                "Happy birthday!", "Wishes from " + salon + ", on Clozest." + line, page("/salons/" + m.shopId(), card),
                java.util.Map.of())
                .in(BirthdayJob.APP_TYPE, java.util.Map.of("salon", salon, "line", line));
    }

    /**
     * WHATSAPP_DAILY_PEOPLE different people in any 24 hours, all salons together, as Meta counts (rolling, not a calendar
     * day). Under {@link WalkInWhatsAppStore#DAY_LOCK}, in the transaction that marks the message as being asked (it ends
     * before the provider is called): a phone counted in the last 24 hours costs nothing more, and its count moves forward
     * to now; otherwise there must be room. No room: this one and every thank-you due before room opens wait for it (the
     * oldest count + 24 hours, or the next 10:00 if that is outside the sending hours), so none is claimed again and again.
     * Null: counted, it may go.
     */
    private Decision countPerson(Message m, Instant now) {
        store.lockDay();
        Instant since = now.minus(DAY);
        Optional<Instant> last = store.countedAt(m.phone());
        boolean already = last.isPresent() && last.get().isAfter(since);
        if (!already && store.peopleSince(since) >= dailyPeople) {
            Instant room = store.oldestSince(since).map(t -> t.plus(DAY)).orElse(now.plus(AFTER_ANOTHER));
            if (!thanksHours(room)) {
                room = nextMorning(room);
            }
            int moved = store.waitForRoom(room, since, now);
            log.info("WhatsApp's {} people for 24 hours are used: {} more thank-yous wait for room", dailyPeople, moved);
            return Decision.waitUntil(room, "DAY_FULL");
        }
        store.countPerson(m.id(), m.phone(), now, last.orElse(null));
        return null;
    }

    // ---------- delivery reports (WhatsAppDeliveries: MSG91's webhook) ----------

    @Override
    public Outcome delivery(UUID ourId, String phone, String status, String code, Instant at) {
        List<String> from = switch (status) {
            case "SENT" -> List.of();
            case "DELIVERED", "FAILED" -> List.of("SENT");
            case "READ" -> List.of("SENT", "DELIVERED");
            default -> null;
        };
        Optional<WalkInWhatsAppStore.Sent> m = store.whatsAppMessage(ourId);
        if (from == null || m.isEmpty() || (phone != null && !phone.equals(m.get().phone()))) {
            return Outcome.NOT_OURS;
        }
        String now = m.get().status();
        if ("SENDING".equals(now)) {
            return m.get().asked() ? Outcome.NOT_YET : Outcome.NOT_OURS;   // MSG91 answered us after its report came
        }
        if (!"SENT".equals(now) && !"UNKNOWN".equals(now)) {
            return Outcome.NOT_OURS;   // deleted or cancelled while it was sent: nothing is kept about it
        }
        store.recordDelivery(ourId, m.get().phone(), status, code, at, from);
        return Outcome.RECORDED;
    }

    @Override
    public Optional<String> phoneOf(UUID ourId) {
        return store.whatsAppMessage(ourId)
                .filter(m -> "SENT".equals(m.status()) || "UNKNOWN".equals(m.status())
                        || ("SENDING".equals(m.status()) && m.asked()))
                .map(WalkInWhatsAppStore.Sent::phone);
    }

    @Scheduled(cron = "0 23 * * * *")
    public void hourly() {
        if (jobs) {
            leases.runExclusively("walk-in-whatsapp-hourly", MAX_ROUND, this::checkReports);
        }
    }

    /**
     * Hourly: the day's rows no longer in any 24 hours go (personal data); and, when the provider reports deliveries
     * (MSG91), thank-yous that went 6 to 7 hours ago without any report are an alert to the super admins (the webhook,
     * its secret or MSG91 is down). Returns how many have no report. Called by tests.
     */
    public int checkReports() {
        Instant now = clock.instant();
        int gone;
        do {
            gone = statements.run(() -> store.forgetDayPeople(now.minus(DAY).minus(Duration.ofHours(1)), BATCH));
        } while (gone == BATCH);
        do {
            gone = statements.run(() -> store.forgetOldSlots(now.minus(DAY).minus(Duration.ofHours(1)), BATCH));
        } while (gone == BATCH);
        if (!templates.deliveryReports()) {
            return 0;
        }
        int missing = statements.run(() -> store.sentWithoutReport(now.minus(REPORT_LOOKS_BACK),
                now.minus(REPORT_WITHIN)));
        if (missing > 0) {
            alerts.send(in.apnidukan.common.notify.SecurityAlerts.Kind.WHATSAPP_REPORTS,
                    "no WhatsApp delivery reports for 6 hours",
                    missing + " thank-you message" + (missing == 1 ? "" : "s") + " went through MSG91 6 to 7 hours "
                            + "before " + alerts.now() + " and no delivery report came for " + (missing == 1 ? "it" : "them")
                            + ".\n\nCheck in MSG91 that the WhatsApp webhook is on (a 4xx answer pauses it), that its URL is "
                            + "https://api.clozest.in/api/v1/webhooks/msg91/whatsapp and that its X-Clozest-Webhook-Secret "
                            + "header is our WHATSAPP_WEBHOOK_SECRET. To stop sending meanwhile: POST "
                            + "/api/v1/admin/whatsapp/pause.");
        }
        return missing;
    }

    /**
     * The safety brake (Nikhil's M3; not a plan cap): more than WHATSAPP_YESES_A_DAY new yeses at one salon in one India
     * day (numbers with no earlier yes there: regulars ticked again don't count) hold all its thank-yous until a super admin
     * releases them (WhatsAppPauses.release); the super admins are told once. The day is the yes's own.
     * Null: it may go.
     */
    private Decision brake(UUID shopId, Instant now, Instant queuedAt) {
        // A hold stays until a super admin releases it, whatever day it was for (Nikhil's and Siddharth's re-check)
        if (store.openHold(shopId)) {
            return Decision.waitUntil(now.plus(HELD_LOOK_AGAIN), "HELD");
        }
        // Judged by the India day the yes was given (the thank-you was queued then), not the day it goes: 200 yeses
        // typed after 21:00 go the next morning, and are counted on their own day
        LocalDate day = indiaDay(queuedAt);
        if (store.hold(shopId, day).isPresent()) {
            return null;   // that day's hold was released by a super admin
        }
        Instant from = day.atStartOfDay(SalonTime.ZONE).toInstant();
        int yeses = store.newYesesOn(shopId, from, day.plusDays(1).atStartOfDay(SalonTime.ZONE).toInstant());
        if (yeses <= yesesADay) {
            return null;
        }
        if (store.addHold(shopId, day, yeses, now)) {
            String name = shops.find(shopId).map(ShopDirectory.ShopCard::name).orElse("a salon");
            alerts.send(in.apnidukan.common.notify.SecurityAlerts.Kind.WHATSAPP_HELD,
                    "a salon's WhatsApp thank-yous are held",
                    name + " (" + shopId + ") gave " + yeses + " new WhatsApp yeses today, more than " + yesesADay
                            + ", by " + alerts.now() + ". Its thank-yous wait until a super admin looks: if the numbers "
                            + "are real walk-ins, release them with POST /api/v1/admin/whatsapp/holds/" + shopId
                            + "/release. Unreleased, they are dropped 3 days after they were queued.");
        }
        return Decision.waitUntil(now.plus(HELD_LOOK_AGAIN), "HELD");
    }

    /** Hidden characters that turn the text's direction. */
    private static final java.util.regex.Pattern BIDI = java.util.regex.Pattern.compile("[\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]");
    /**
     * Six or more digits, also written apart: by spaces or ().+-/, and at most one letter in each gap, any case
     * (98765x43210, 98765X43210), so ordinary words between numbers ("10am to 8pm") never join them.
     */
    static final java.util.regex.Pattern SIX_DIGITS = java.util.regex.Pattern.compile(
            "\\p{Nd}(?:[\\s().+\\-/,]*\\p{L}?[\\s().+\\-/,]*\\p{Nd}){5,}",
            java.util.regex.Pattern.UNICODE_CHARACTER_CLASS);

    /**
     * What may not stand in a WhatsApp value (api.md, "What may stand in a message"): a link, a run of 6 or more digits
     * (a phone number however written), a line break, or a character that turns the text's direction.
     */
    static boolean badValue(String v) {
        return v == null || v.isBlank() || in.apnidukan.common.notify.LockScreenName.hasLink(v)
                || SIX_DIGITS.matcher(v).find() || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0
                || BIDI.matcher(v).find();
    }

    /** A thank-you's hours: 10:00 to 21:00 India time. */
    static boolean thanksHours(Instant now) {
        LocalTime t = LocalTime.ofInstant(now, SalonTime.ZONE);
        return !t.isBefore(THANKS_FROM) && t.isBefore(UNTIL);
    }

    /**
     * This month's thank-yous for the salon (Subscription's line; India time).
     * @param cap  0: there is no monthly count since 21 Dec 2026 (was the plan's 150 or 300)
     * @param live WhatsApp is set up (Deepak 3): false, the line says messages aren't on yet, never that they go
     */
    public record MonthView(int used, int cap, LocalDate month, boolean live) {
    }

    public MonthView month(UUID shopId) {
        LocalDate month = LocalDate.ofInstant(clock.instant(), SalonTime.ZONE).withDayOfMonth(1);
        return new MonthView(store.sentIn(shopId, month), 0, month, live());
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

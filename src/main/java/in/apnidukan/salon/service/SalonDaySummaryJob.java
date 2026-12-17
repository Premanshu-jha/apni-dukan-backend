package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.common.notify.IndianRupees;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.SalonSummaryStore;
import in.apnidukan.salon.repo.SalonSummaryStore.BarberDay;
import in.apnidukan.salon.domain.SummarySettings.Kind;
import in.apnidukan.salon.repo.SalonSummaryStore.Member;
import in.apnidukan.salon.domain.SummarySettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The salon's day, said before it starts, so nobody has to open the app to know it:
 * <ul>
 *   <li>the morning summary, from 8:00 India time: "Today: 6 bookings · First at 10:30 AM with Raju";</li>
 *   <li>the evening summary, from 20:00: "Tomorrow: 4 bookings · First at 9:30 AM with Suresh", to plan the next
 *       day;</li>
 *   <li>on Pro, the Monday summary, Mondays from 8:00 to the owner: "Last week: 23 visits (the week before: 18),
 *       ₹12450 recorded, 4 new customers.", opening the Dashboard; not sent when the salon had no visits last week
 *       (closed all week: nothing to say). The owner can switch it off like the other two.</li>
 * </ul>
 * Only on a day with bookings (online ones and walk-ins kept for later, CONFIRMED and still to come). The owner and
 * the helpers get the whole salon's; each barber with a sign-in gets his own (someone who is both, the salon's).
 * Anyone can switch either off (salon_summary_settings). In-app messages and push only (SALON_ types), never SMS.
 *
 * Each salon gets each summary once a day: the row in salon_summary_sent is written in the same transaction that
 * queues its messages, so two servers, a restart or a slow round never send it twice. A summary not sent by the end of
 * its window (11:00 and 22:00: the job was down) is left out, not sent late. Salons are taken a batch at a time: a
 * batch is three short queries (the salons due, their barbers' days, their owners and helpers, plus settings).
 */
@Component
public class SalonDaySummaryJob {

    private static final Logger log = LoggerFactory.getLogger(SalonDaySummaryJob.class);

    static final String TODAY_TYPE = "SALON_DAY_SUMMARY";
    static final String TOMORROW_TYPE = "SALON_TOMORROW_SUMMARY";
    /** The Monday summary (Pro): last week's numbers, to the owner; it opens the Dashboard. */
    static final String WEEK_TYPE = "SALON_WEEK_SUMMARY";
    static final String WEEK_URL = "/salon/dashboard";
    static final LocalTime MORNING_FROM = LocalTime.of(8, 0);
    static final LocalTime MORNING_UNTIL = LocalTime.of(11, 0);
    static final LocalTime EVENING_FROM = LocalTime.of(20, 0);
    static final LocalTime EVENING_UNTIL = LocalTime.of(22, 0);
    private static final Duration MAX_ROUND = Duration.ofMinutes(5);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
            .withZone(SalonTime.ZONE);

    private final SalonSummaryStore store;
    /** The salons' plans: the Monday summary goes to Pro salons only. */
    private final SalonFeatures features;
    private final Notifications notifications;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean enabled;
    private final int batchSize;

    public SalonDaySummaryJob(SalonSummaryStore store, SalonFeatures features, Notifications notifications,
                              JobLeases leases, LongStatements statements, Clock clock,
                              @Value("${app.jobs.enabled:true}") boolean enabled,
                              @Value("${app.jobs.summary-batch:200}") int batchSize) {
        this.store = store;
        this.features = features;
        this.notifications = notifications;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.enabled = enabled;
        this.batchSize = Math.max(1, batchSize);   // a wrong setting still sends, a few at a time
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("salon-day-summaries", MAX_ROUND, this::runOnce);
        }
    }

    /** One round: the summary whose window this is, salon batch by batch; returns how many messages it queued. */
    public int runOnce() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        ZonedDateTime here = now.atZone(SalonTime.ZONE);
        LocalTime time = here.toLocalTime();
        LocalDate today = here.toLocalDate();
        int sent = 0;
        if (!time.isBefore(MORNING_FROM) && time.isBefore(MORNING_UNTIL)) {
            sent = all(Kind.MORNING, today, now, now, dayStart(today.plusDays(1)));
            if (here.getDayOfWeek() == java.time.DayOfWeek.MONDAY) {
                sent += weekly(today, now);   // Pro: last week's numbers, in the same window
            }
        } else if (!time.isBefore(EVENING_FROM) && time.isBefore(EVENING_UNTIL)) {
            LocalDate tomorrow = today.plusDays(1);
            sent = all(Kind.EVENING, tomorrow, now, dayStart(tomorrow), dayStart(tomorrow.plusDays(1)));
        } else if (time.getHour() == 3) {
            // At night, the marks of past days go (a week is plenty to stop a repeat)
            statements.run(() -> store.removeSentBefore(today.minusDays(7), 10_000));
        }
        if (sent > 0) {
            log.info("Queued {} day summaries", sent);
        }
        return sent;
    }

    private int all(Kind kind, LocalDate day, Instant now, Instant from, Instant to) {
        if (store.done(day, kind)) {
            return 0;   // everyone had it: no search of the day's bookings every minute until the window closes
        }
        int sent = 0;
        int taken;
        int rounds = 0;
        do {
            int[] counts = statements.run(() -> batch(kind, day, now, from, to));
            taken = counts[0];
            sent += counts[1];
            rounds++;
        } while (taken == batchSize);
        if (rounds == 1 && taken == 0) {
            store.markDone(day, kind, now);
        }
        return sent;
    }

    /** One batch of salons: {salons taken, messages queued}. */
    private int[] batch(Kind kind, LocalDate day, Instant now, Instant from, Instant to) {
        List<UUID> due = store.salonsDue(day, kind, from, to, batchSize);
        List<UUID> mine = store.markSent(day, kind, due, now);
        if (mine.isEmpty()) {
            return new int[] {due.size(), 0};
        }
        Map<UUID, List<BarberDay>> days = SalonSummaryStore.bySalon(store.barberDays(mine, from, to), BarberDay::shopId);
        Map<UUID, List<Member>> runners = SalonSummaryStore.bySalon(store.runners(mine), Member::shopId);
        Set<UUID> people = new HashSet<>();
        runners.values().forEach(list -> list.forEach(m -> people.add(m.userId())));
        days.values().forEach(list -> list.stream().map(BarberDay::login).filter(java.util.Objects::nonNull)
                .forEach(people::add));
        Map<UUID, SummarySettings> settings = store.settings(people);
        List<Notice> out = new ArrayList<>();
        String url = kind == Kind.MORNING ? "/salon/day" : "/salon/day?date=" + day;
        for (UUID shop : mine) {
            List<BarberDay> barbers = days.getOrDefault(shop, List.of());
            if (barbers.isEmpty()) {
                continue;   // its last booking was cancelled between the two queries
            }
            Set<UUID> told = new LinkedHashSet<>();
            BarberDay first = barbers.stream().min(Comparator.comparing(BarberDay::first)).orElseThrow();
            int total = barbers.stream().mapToInt(BarberDay::count).sum();
            for (Member m : runners.getOrDefault(shop, List.of())) {
                if (told.add(m.userId()) && wants(settings, m.userId(), kind)) {
                    out.add(notice(m.userId(), kind, url, total, first, false, now));
                }
            }
            for (BarberDay b : barbers) {
                if (b.login() != null && told.add(b.login()) && wants(settings, b.login(), kind)) {
                    out.add(notice(b.login(), kind, url, b.count(), b, true, now));
                }
            }
        }
        notifications.queueAll(out);
        return new int[] {due.size(), out.size()};
    }

    private static boolean wants(Map<UUID, SummarySettings> settings, UUID user, Kind kind) {
        return settings.getOrDefault(user, SummarySettings.BOTH).wants(kind);
    }

    /**
     * The words: the number of bookings in the title, the first one's time and barber in the body (his own: no
     * name). Keys: SALON_DAY_SUMMARY / SALON_TOMORROW_SUMMARY, with _MINE for a barber's own and _ONE for a single
     * booking.
     */
    static Notice notice(UUID to, Kind kind, String url, int count, BarberDay first, boolean own, Instant now) {
        String type = kind == Kind.MORNING ? TODAY_TYPE : TOMORROW_TYPE;
        String key = type + (own ? "_MINE" : "") + (count == 1 ? "_ONE" : "");
        String when = kind == Kind.MORNING ? "Today" : "Tomorrow";
        String time = TIME.format(first.first());
        String title = own
                ? when + ": " + (count == 1 ? "1 booking for you" : count + " bookings for you")
                : when + ": " + (count == 1 ? "1 booking" : count + " bookings");
        String body = (count == 1 ? "At " : "First at ") + time + (own ? "" : " with " + first.name()) + ". "
                + (kind == Kind.MORNING ? "Open Today to see " + (count == 1 ? "it." : "them all.")
                : "Plan your day.");
        return new Notice(to, type, null, now, title, body, url, Map.of())
                .in(key, Map.of("count", count, "time", time, "barber", first.name()));
    }

    // ---------- the Monday summary (Pro) ----------

    /**
     * The Monday summary for the week before {@code monday}: each Pro salon with a visit last week (none: nothing to
     * say, not sent), to its owner unless they switched it off. A salon whose summary was decided this Monday (sent,
     * or not on Pro) is marked, so it is looked at once.
     */
    private int weekly(LocalDate monday, Instant now) {
        if (store.done(monday, Kind.WEEKLY)) {
            return 0;
        }
        Instant to = dayStart(monday);
        Instant from = dayStart(monday.minusDays(7));
        Instant before = dayStart(monday.minusDays(14));
        SalonFeatures.Cache plans = features.cache();
        int sent = 0;
        int taken;
        int rounds = 0;
        do {
            int[] counts = statements.run(() -> weeklyBatch(monday, now, before, from, to, plans));
            taken = counts[0];
            sent += counts[1];
            rounds++;
        } while (taken == batchSize);
        if (rounds == 1 && taken == 0) {
            store.markDone(monday, Kind.WEEKLY, now);
        }
        return sent;
    }

    private int[] weeklyBatch(LocalDate monday, Instant now, Instant before, Instant from, Instant to,
                              SalonFeatures.Cache plans) {
        List<UUID> due = store.weeklyDue(monday, from, to, batchSize);
        List<UUID> pro = store.markSent(monday, Kind.WEEKLY, due, now).stream().filter(plans::pro).toList();
        Map<UUID, List<Member>> owners = SalonSummaryStore.bySalon(store.owners(pro), Member::shopId);
        Set<UUID> people = new HashSet<>();
        owners.values().forEach(list -> list.forEach(m -> people.add(m.userId())));
        Map<UUID, SummarySettings> settings = store.settings(people);
        List<Notice> out = new ArrayList<>();
        for (UUID shop : pro) {
            List<Member> owner = owners.getOrDefault(shop, List.of()).stream()
                    .filter(m -> wants(settings, m.userId(), Kind.WEEKLY)).toList();
            if (owner.isEmpty()) {
                continue;
            }
            SalonSummaryStore.Week week = store.week(shop, before, from, to);
            if (week.visits() == 0) {
                continue;   // its visits were changed since (nothing to say)
            }
            for (Member m : owner) {
                out.add(weekNotice(m.userId(), week, now));
            }
        }
        notifications.queueAll(out);
        return new int[] {due.size(), out.size()};
    }

    /**
     * "Last week: 23 visits" (one visit: the _ONE text, "Last week: 1 visit"; one new customer: _NEWONE, "1 new
     * customer"), "The week before: 18. ₹12,450 recorded,
     * 4 new customers." (the rupees with Indian grouping). Opens the Dashboard
     * (/salon/dashboard: the partner app opens only /salon/... links). Values for the app's
     * notifications.weekSummaryBody: visits, before, income (rupees), newCustomers.
     */
    static Notice weekNotice(UUID to, SalonSummaryStore.Week week, Instant now) {
        String rupees = IndianRupees.format(week.incomePaise() / 100);
        boolean one = week.visits() == 1;
        boolean oneNew = week.newCustomers() == 1;
        String title = one ? "Last week: 1 visit" : "Last week: " + week.visits() + " visits";
        String body = "The week before: " + week.before() + ". ₹" + rupees + " recorded, "
                + (oneNew ? "1 new customer." : week.newCustomers() + " new customers.");
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("visits", week.visits());
        values.put("before", week.before());
        values.put("income", rupees);
        values.put("newCustomers", week.newCustomers());
        return new Notice(to, WEEK_TYPE, null, now, title, body, WEEK_URL, Map.of())
                .in(WEEK_TYPE + (one ? "_ONE" : "") + (oneNew ? "_NEWONE" : ""), values);
    }

    private static Instant dayStart(LocalDate day) {
        return day.atStartOfDay(SalonTime.ZONE).toInstant();
    }
}

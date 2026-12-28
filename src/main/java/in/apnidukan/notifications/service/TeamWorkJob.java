package in.apnidukan.notifications.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.TeamWork;
import in.apnidukan.common.notify.TeamWork.Item;
import in.apnidukan.common.notify.TeamWork.Summary;
import in.apnidukan.notifications.repo.TeamDeviceStore;
import in.apnidukan.notifications.repo.TeamDeviceStore.Told;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Every 15 seconds, on one server at a time: asks each module what waits for the team ({@link TeamWork}) and queues a
 * notification for what a person wasn't told yet, or has read since and it came back. Several messages in a row on one
 * ticket are one notification until the ticket is opened. It only reads what is saved, so a customer's message, a
 * booking or a payment never waits for it, and one that rolls back is never told. Nobody has notifications on: it
 * looks at nothing. What was told and what is queued are written together, so a server stopping in between neither
 * loses one nor tells it twice.
 */
@Component
public class TeamWorkJob {

    static final String JOB = "team-work";
    /** More new things of one kind than this at once are one notification ("12 tickets need you"). */
    static final int EACH = 3;
    private static final Logger log = LoggerFactory.getLogger(TeamWorkJob.class);

    private final List<TeamWork> work;
    private final TeamDeviceStore store;
    private final NotificationService notifications;
    private final JobLeases leases;
    private final TransactionOperations transactions;
    private final Clock clock;
    private final boolean enabled;

    public TeamWorkJob(List<TeamWork> work, TeamDeviceStore store, NotificationService notifications,
                       JobLeases leases, TransactionOperations transactions, Clock clock,
                       @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.work = List.copyOf(work);
        this.store = store;
        this.notifications = notifications;
        this.leases = leases;
        this.transactions = transactions;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 45_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively(JOB, Duration.ofMinutes(2), this::runOnce);
        }
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 600_000)
    public void forgetDeadBrowsers() {
        if (enabled) {
            store.forgetDead(clock.instant(), 500);
        }
    }

    /** One round; returns how many notifications it queued. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        Map<UUID, Boolean> people = store.people(now);
        if (people.isEmpty()) {
            return 0;
        }
        TeamWork.Team team = new TeamWork.Team(people.keySet(), people.entrySet().stream()
                .filter(Map.Entry::getValue).map(Map.Entry::getKey).collect(Collectors.toSet()));
        int queued = 0;
        for (TeamWork one : work) {
            try {
                Integer told = transactions.execute(s -> tell(one, team, now));
                queued += told == null ? 0 : told;
            } catch (RuntimeException e) {   // one module's trouble never silences the others; tried again next round
                log.warn("Team notifications of {} failed: {}", one.kinds(), e.getClass().getSimpleName());
            }
        }
        return queued;
    }

    /**
     * One module's work, in one transaction. Rounds take turns (a lock until it ends): the lease is for 2 minutes, and a
     * server that hung longer than that would otherwise tell the same thing beside the next one.
     */
    private int tell(TeamWork source, TeamWork.Team team, Instant now) {
        store.lockRound();
        List<Item> waiting = source.waiting(team, now);
        Set<UUID> people = team.everyone();
        Map<Told, Long> had = store.told(people);
        had.keySet().removeIf(t -> !source.kinds().contains(t.kind()));
        Map<Told, Long> remember = new HashMap<>();
        Set<Told> still = new HashSet<>();
        Map<List<Object>, List<Item>> news = new LinkedHashMap<>();
        for (Item i : waiting) {
            if (!people.contains(i.userId())) {
                continue;
            }
            Told key = new Told(i.userId(), i.kind(), i.item());
            still.add(key);
            if (i.later()) {
                continue;   // not told, and not remembered as if it had been
            }
            Long before = had.get(key);
            boolean tell = !i.known() && (before == null || (i.mark() > before && before <= i.readUpTo()));
            if (tell) {
                news.computeIfAbsent(List.of(i.userId(), i.kind()), k -> new ArrayList<>()).add(i);
            }
            if (before == null || tell || i.mark() < before) {
                remember.put(key, i.mark());
            }
        }
        store.remember(remember, now);
        store.forget(had.keySet().stream().filter(t -> !still.contains(t)).toList());
        List<Notice> notices = new ArrayList<>();
        news.forEach((who, items) -> {
            if (items.size() <= EACH) {
                items.forEach(i -> notices.add(new Notice(i.userId(), i.kind(), null, now, i.title(), i.body(), i.url(),
                        Map.of())));
            } else {
                Item first = items.get(0);
                Summary all = source.summary(first.kind(), items.size());
                notices.add(new Notice(first.userId(), first.kind(), null, now, all.title(), all.body(), all.url(),
                        Map.of()));
            }
        });
        if (!notices.isEmpty()) {
            notifications.queueAll(notices);
        }
        return notices.size();
    }
}

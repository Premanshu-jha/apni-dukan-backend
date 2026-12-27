package in.apnidukan.salon.service;

import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.salon.domain.CardCheck.By;
import in.apnidukan.salon.domain.CardCheck.LockedKind;
import in.apnidukan.salon.domain.CardCheck.WhyLocked;
import in.apnidukan.salon.domain.CardCheck.WhyPerson;
import in.apnidukan.salon.domain.CardCheckRules;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.CardCheckStore;
import in.apnidukan.salon.repo.CardCheckStore.Taken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks owners' own card pictures and words, every 15 seconds on one server at a time: the smaller model first, the bigger
 * one when that finds anything at all ({@link CardCheckRules}). No transaction is open while a picture is read or the AI
 * thinks. Nothing passes unchecked, whatever goes wrong: no answer is tried again after 1, 2, 4 ... minutes, at most an
 * hour; an answer we can't use, three times; over the day's limit it is tried again every hour until tomorrow's money. What
 * isn't decided {@link #GIVE_UP} after the AI could have looked, also while the check is switched off, goes to our team, and
 * so does what {@value #MAX_BEGUN} servers began and never ended.
 *
 * <p>A picture the AI refuses to look at, or that may be a sexual one of a child, is locked away at once
 * ({@link CardVerdicts#locked}); nobody of our team is shown it, and the super admins get an email.
 *
 * <p>The lease is for one small slice, and taken again for the next: a server that stops in the middle holds the others up
 * for minutes only. Should two ever work at once, each check is still taken by one, and only the answer of the last try
 * counts (CardCheckStore).
 */
@Component
public class CardCheckJob {

    private static final Logger log = LoggerFactory.getLogger(CardCheckJob.class);
    static final int BATCH = 2;
    static final int MAX_UNUSABLE = 3;
    static final int MAX_BEGUN = 2;
    static final Duration GIVE_UP = Duration.ofHours(24);
    static final Duration MAX_ROUND = Duration.ofMinutes(5);
    /** A slice takes less: two checks, each at most two questions of 65 seconds, one picture read, and a moment of work. */
    static final Duration CLAIM_FOR = Duration.ofMinutes(7);
    static final Duration MAX_WAIT = Duration.ofHours(1);
    /** Over the day's limit: the limit may be raised, or a wrong one put right. */
    static final Duration LIMIT_AGAIN = Duration.ofHours(1);
    private static final long MAX_BYTES = 10L * 1024 * 1024;

    private final CardCheckStore checks;
    private final CardVerdicts verdicts;
    private final CardCheckBudget budget;
    private final CardCheckSettings settings;
    private final ObjectProvider<CardChecker> checker;
    private final FileRefs files;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean jobs;

    CardCheckJob(CardCheckStore checks, CardVerdicts verdicts, CardCheckBudget budget, CardCheckSettings settings,
                 ObjectProvider<CardChecker> checker, FileRefs files, JobLeases leases, Clock clock,
                 @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.checks = checks;
        this.verdicts = verdicts;
        this.budget = budget;
        this.settings = settings;
        this.checker = checker;
        this.files = files;
        this.leases = leases;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 50_000)
    public void scheduled() {
        if (!jobs) {
            return;
        }
        Instant started = clock.instant();
        AtomicInteger taken = new AtomicInteger();
        do {
            taken.set(0);
            leases.runExclusively("card-checks", CLAIM_FOR, () -> taken.set(slice()));
        } while (taken.get() == BATCH && Duration.between(started, clock.instant()).compareTo(MAX_ROUND) < 0);
    }

    /** Apart from the checks themselves: should those hang, our team still gets what waits too long. */
    @Scheduled(fixedDelay = 300_000, initialDelay = 70_000)
    public void scheduledLate() {
        if (jobs) {
            late();
        }
    }

    /** One statement each, safe on every server at once. */
    public void late() {
        checks.approvedNow(now());
        int late = checks.lateToPerson(clock.instant().minus(GIVE_UP), now());
        if (late > 0) {
            log.warn("{} card checks without an answer for a day: for our team", late);
        }
    }

    /** Slices until none is due; returns how many checks were taken. For tests. */
    public int runOnce() {
        late();
        int all = 0;
        int taken;
        do {
            taken = slice();
            all += taken;
        } while (taken == BATCH);
        return all;
    }

    private int slice() {
        CardChecker ai = checker.getIfAvailable();
        if (ai == null || !settings.on()) {
            return 0;
        }
        Instant now = now();
        checks.approvedNow(now);
        List<Taken> due = checks.claim(now, now.plus(CLAIM_FOR), BATCH);
        due.forEach(t -> check(ai, t));
        return due.size();
    }

    private void check(CardChecker ai, Taken t) {
        try {
            if (t.begun() > MAX_BEGUN) {
                log.error("Card check {} was begun {} times and never ended: for our team", t.check().id(), t.begun() - 1);
                checks.toPerson(t, WhyPerson.NO_ANSWER, now());
                return;
            }
            CardChecks.Unchecked what = verdicts.toAsk(t).orElse(null);
            if (what == null) {
                return;
            }
            byte[] picture = null;
            boolean second = t.second() || settings.onlySecond();
            boolean marks = false;
            if (what.picture() != null) {
                picture = files.read(what.picture(), MAX_BYTES).orElse(null);
                if (picture == null) {   // can't happen while a card has it
                    verdicts.refused(t, By.CODE, CardPart.PICTURE, CardRefusal.NOT_CLEAR);
                    return;
                }
                switch (QrCodes.look(picture)) {
                    case CODE -> {
                        verdicts.refused(t, By.CODE, CardPart.PICTURE, CardRefusal.QR_CODE);
                        return;
                    }
                    case MANY_MARKS -> {
                        second = true;
                        marks = true;
                    }
                    case NONE -> {
                    }
                }
            }
            Next next = second ? Next.bigger(t.doubt()) : ask(ai, t, picture, what.words(), false, false, marks);
            if (next != Next.NOTHING) {
                ask(ai, t, picture, what.words(), true, next == Next.BIGGER_WITH_DOUBT, marks);
            }
        } catch (RuntimeException e) {   // storage or the database: later
            log.warn("Card check {} failed: {}", t.check().id(), e.getClass().getSimpleName());
            checks.failed(t, now().plus(wait(t.failures() + 1)));
        }
    }

    /** What to do after an answer; a doubt is one about a child, left by the smaller model, also by not answering. */
    enum Next {
        NOTHING, BIGGER, BIGGER_WITH_DOUBT;

        static Next bigger(boolean doubt) {
            return doubt ? BIGGER_WITH_DOUBT : BIGGER;
        }
    }

    /** @param marks more corner marks of QR codes than we read: not fine on the AI's word alone */
    private Next ask(CardChecker ai, Taken t, byte[] picture, String words, boolean second, boolean doubt, boolean marks) {
        Optional<CardCheckBudget.Held> held = budget.hold(second);
        if (held.isEmpty()) {
            Instant again = now().plus(LIMIT_AGAIN);
            checks.wait(t, again.isBefore(tomorrow()) ? again : tomorrow());
            return Next.NOTHING;
        }
        CardChecker.Report said;
        try {
            said = ai.check(second, picture, words);
        } catch (CardChecker.NoAnswerException e) {
            budget.noAnswer(held.get(), e.maybeBilled());
            if (e.problem() != null) {
                budget.problem(e.problem());
            }
            checks.failed(t, now().plus(wait(t.failures() + 1)));
            return Next.NOTHING;
        } catch (CardChecker.UnusableException e) {
            budget.settle(held.get(), e.inputTokens(), e.outputTokens());
            if (!second) {
                // Put away meanwhile: still looked at when it may be a sexual picture of a child, for the lock
                return checks.toSecond(t, e.declined()) || e.declined() ? Next.bigger(e.declined()) : Next.NOTHING;
            }
            if (e.declined() && picture != null) {
                lock(t, By.SECOND, CardRefusal.UNSURE, WhyLocked.NO_LOOK);
            } else if (t.unusable() + 1 >= MAX_UNUSABLE) {
                checks.toPerson(t, WhyPerson.NO_ANSWER, now());
            } else {
                checks.unusable(t, now().plus(Duration.ofMinutes(5L * (t.unusable() + 1))));
            }
            return Next.NOTHING;
        } catch (RuntimeException e) {
            budget.noAnswer(held.get(), true);
            throw e;
        }
        budget.settle(held.get(), said.inputTokens(), said.outputTokens());
        budget.answered();
        By by = second ? By.SECOND : By.FIRST;
        CardCheckRules.Outcome o = CardCheckRules.decide(said.facts(), t.salonName(), words, second, doubt);
        switch (o.answer()) {
            case PASS -> {
                if (marks) {
                    checks.toPerson(t, WhyPerson.QR_CODE, now());
                } else {
                    verdicts.passed(t, by, o.madeWithAi());
                }
            }
            case REFUSE -> {
                if (o.child()) {
                    lock(t, by, o.reason(), WhyLocked.CHILD);
                } else {
                    verdicts.refused(t, by, o.part(), o.reason());
                }
            }
            case PERSON -> checks.toPerson(t, WhyPerson.SPEAKS, now());
            case SECOND -> {
                boolean child = CardCheckRules.childSexual(said.facts());
                return checks.toSecond(t, child) || child ? Next.bigger(child) : Next.NOTHING;
            }
        }
        return Next.NOTHING;
    }

    private void lock(Taken t, By by, CardRefusal reason, WhyLocked why) {
        if (verdicts.locked(t, by, reason, why)) {
            budget.lockedEmail(LockedKind.CARD, why, t.check().picture());
        }
    }

    /** 1, 2, 4 ... minutes, at most {@link #MAX_WAIT}. */
    static Duration wait(int failures) {
        Duration wait = Duration.ofMinutes(1L << Math.min(failures - 1, 10));
        return wait.compareTo(MAX_WAIT) > 0 ? MAX_WAIT : wait;
    }

    private Instant tomorrow() {
        return LocalDate.ofInstant(clock.instant(), SalonTime.ZONE).plusDays(1).atStartOfDay(SalonTime.ZONE).toInstant();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

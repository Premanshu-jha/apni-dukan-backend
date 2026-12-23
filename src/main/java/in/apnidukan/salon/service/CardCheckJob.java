package in.apnidukan.salon.service;

import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardCheck.By;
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

/**
 * Checks owners' own card pictures and words, every 15 seconds on one server at a time: the smaller model first, the bigger
 * one when that finds anything at all ({@link CardCheckRules}). No transaction is open while a picture is read or the AI
 * thinks. Nothing passes unchecked, whatever goes wrong: no answer is tried again after 1, 2, 4 ... minutes, at most an
 * hour; an answer we can't use, three times; over the day's limit it waits for tomorrow. What isn't decided after
 * {@link #GIVE_UP}, also while the check is switched off, goes to our team.
 *
 * Should two servers ever work at once (a lease ran out), each check is still taken by one, and only the answer of the last
 * try counts (CardCheckStore).
 */
@Component
public class CardCheckJob {

    private static final Logger log = LoggerFactory.getLogger(CardCheckJob.class);
    static final int BATCH = 5;
    static final int MAX_UNUSABLE = 3;
    static final Duration GIVE_UP = Duration.ofHours(24);
    static final Duration MAX_ROUND = Duration.ofMinutes(5);
    /** A slice takes less: five checks, each at most two questions of 65 seconds and one picture read. */
    static final Duration CLAIM_FOR = Duration.ofMinutes(15);
    static final Duration MAX_WAIT = Duration.ofHours(1);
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
        if (jobs) {
            leases.runExclusively("card-checks", MAX_ROUND.plus(CLAIM_FOR), this::runOnce);
        }
    }

    /** One round; returns how many checks were taken. Called by tests too. */
    public int runOnce() {
        Instant started = clock.instant();
        int late = checks.lateToPerson(started.minus(GIVE_UP), now());
        if (late > 0) {
            log.warn("{} card checks without an answer for a day: for our team", late);
        }
        CardChecker ai = checker.getIfAvailable();
        if (ai == null || !settings.on()) {
            return 0;
        }
        int taken = 0;
        List<Taken> due;
        do {
            Instant now = now();
            due = checks.claim(now, now.plus(CLAIM_FOR), BATCH);
            for (Taken t : due) {
                check(ai, t);
                taken++;
            }
        } while (due.size() == BATCH && Duration.between(started, clock.instant()).compareTo(MAX_ROUND) < 0);
        return taken;
    }

    private void check(CardChecker ai, Taken t) {
        try {
            CardCheck c = t.check();
            byte[] picture = null;
            if (c.picture() != null) {
                picture = files.read(c.picture(), MAX_BYTES).orElse(null);
                if (picture == null) {   // can't happen while a card has it
                    verdicts.refused(t, By.CODE, CardPart.PICTURE, CardRefusal.NOT_CLEAR, false);
                    return;
                }
                if (!t.second() && QrCodes.readable(picture)) {
                    verdicts.refused(t, By.CODE, CardPart.PICTURE, CardRefusal.QR_CODE, false);
                    return;
                }
            }
            boolean decided = !t.second() && !settings.onlySecond() && ask(ai, t, picture, false);
            if (!decided) {
                ask(ai, t, picture, true);
            }
        } catch (RuntimeException e) {   // storage or the database: later
            log.warn("Card check {} failed: {}", t.check().id(), e.getClass().getSimpleName());
            checks.failed(t, now().plus(wait(t.failures() + 1)));
        }
    }

    /** False: the bigger model must be asked now. */
    private boolean ask(CardChecker ai, Taken t, byte[] picture, boolean second) {
        Optional<CardCheckBudget.Held> held = budget.hold(second);
        if (held.isEmpty()) {
            checks.wait(t, tomorrow());
            return true;
        }
        CardChecker.Report said;
        try {
            said = ai.check(second, picture, t.words());
        } catch (CardChecker.NoAnswerException e) {
            budget.noAnswer(held.get(), e.maybeBilled());
            if (e.problem() != null) {
                budget.problem(e.problem());
            }
            checks.failed(t, now().plus(wait(t.failures() + 1)));
            return true;
        } catch (CardChecker.UnusableException e) {
            budget.settle(held.get(), e.inputTokens(), e.outputTokens());
            if (!second) {
                return !checks.toSecond(t);
            }
            if (t.unusable() + 1 >= MAX_UNUSABLE) {
                checks.toPerson(t, WhyPerson.NO_ANSWER, now());
            } else {
                checks.unusable(t, now().plus(Duration.ofMinutes(5L * (t.unusable() + 1))));
            }
            return true;
        } catch (RuntimeException e) {
            budget.noAnswer(held.get(), true);
            throw e;
        }
        budget.settle(held.get(), said.inputTokens(), said.outputTokens());
        budget.answered();
        CardCheckRules.Outcome o = CardCheckRules.decide(said.facts(), t.salonName(), t.words(), second);
        By by = second ? By.SECOND : By.FIRST;
        switch (o.answer()) {
            case PASS -> verdicts.passed(t, by, o.madeWithAi());
            case REFUSE -> {
                if (verdicts.refused(t, by, o.part(), o.reason(), o.child()) && o.child()) {
                    budget.email("Clozest: a card picture was locked", "The check of a salon's own card picture found what may "
                            + "be a sexual picture of a child. Nobody can open it, the salon's own pictures are stopped, and "
                            + "it isn't deleted. Follow the written procedure; don't look for the picture or send it on. "
                            + "Check: " + t.check().id());
                }
            }
            case PERSON -> checks.toPerson(t, WhyPerson.SPEAKS, now());
            case SECOND -> {
                return !checks.toSecond(t);
            }
        }
        return true;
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

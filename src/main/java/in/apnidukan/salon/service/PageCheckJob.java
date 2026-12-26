package in.apnidukan.salon.service;

import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.salon.domain.CardCheck.By;
import in.apnidukan.salon.domain.CardCheck.LockedKind;
import in.apnidukan.salon.domain.CardCheck.WhyLocked;
import in.apnidukan.salon.domain.CardCheck.WhyPerson;
import in.apnidukan.salon.domain.CardCheckRules;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.PageCheckStore.Taken;
import in.apnidukan.salon.service.CardCheckJob.Next;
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
 * Checks what owners write and photograph for their salons' pages, as CardCheckJob does their cards: the same questions, models,
 * rules (CardCheckRules), money a day and waiting times, every 15 seconds on one server at a time. No transaction is open while a
 * picture is read or the AI thinks. Nothing passes unchecked, whatever goes wrong; what isn't decided a day after the AI could have
 * looked goes to our team.
 */
@Component
public class PageCheckJob {

    private static final Logger log = LoggerFactory.getLogger(PageCheckJob.class);
    private static final long MAX_BYTES = 10L * 1024 * 1024;

    private final PageCheckStore checks;
    private final PageVerdicts verdicts;
    private final CardCheckBudget budget;
    private final CardCheckSettings settings;
    private final ObjectProvider<CardChecker> checker;
    private final FileRefs files;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean jobs;

    PageCheckJob(PageCheckStore checks, PageVerdicts verdicts, CardCheckBudget budget, CardCheckSettings settings,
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

    @Scheduled(fixedDelay = 15_000, initialDelay = 57_000)
    public void scheduled() {
        if (!jobs) {
            return;
        }
        Instant started = clock.instant();
        AtomicInteger taken = new AtomicInteger();
        do {
            taken.set(0);
            leases.runExclusively("page-checks", CardCheckJob.CLAIM_FOR, () -> taken.set(slice()));
        } while (taken.get() == CardCheckJob.BATCH
                && Duration.between(started, clock.instant()).compareTo(CardCheckJob.MAX_ROUND) < 0);
    }

    /** Apart from the checks themselves: should those hang, our team still gets what waits too long. */
    @Scheduled(fixedDelay = 300_000, initialDelay = 80_000)
    public void scheduledLate() {
        if (jobs) {
            late();
        }
    }

    /** One statement each, safe on every server at once. */
    void late() {
        checks.approvedNow(now());
        int late = checks.lateToPerson(clock.instant().minus(CardCheckJob.GIVE_UP), now());
        if (late > 0) {
            log.warn("{} page checks without an answer for a day: for our team", late);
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
        } while (taken == CardCheckJob.BATCH);
        return all;
    }

    private int slice() {
        CardChecker ai = checker.getIfAvailable();
        if (ai == null || !settings.on()) {
            return 0;
        }
        Instant now = now();
        checks.approvedNow(now);
        List<Taken> due = checks.claim(now, now.plus(CardCheckJob.CLAIM_FOR), CardCheckJob.BATCH);
        due.forEach(t -> check(ai, t));
        return due.size();
    }

    private void check(CardChecker ai, Taken t) {
        try {
            if (t.begun() > CardCheckJob.MAX_BEGUN) {
                log.error("Page check {} was begun {} times and never ended: for our team", t.check().id(), t.begun() - 1);
                checks.toPerson(t, WhyPerson.NO_ANSWER, now());
                return;
            }
            if (!verdicts.stillAsked(t.check())) {
                return;
            }
            byte[] picture = null;
            boolean second = t.second() || settings.onlySecond();
            boolean marks = false;
            if (!t.check().words()) {
                picture = t.file() == null ? null : files.read(t.file(), MAX_BYTES).orElse(null);
                if (picture == null) {
                    verdicts.refused(t, By.CODE, CardRefusal.NOT_CLEAR);
                    return;
                }
                switch (QrCodes.look(picture)) {
                    case CODE -> {
                        verdicts.refused(t, By.CODE, CardRefusal.QR_CODE);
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
            Next next = second ? Next.bigger(t.doubt()) : ask(ai, t, picture, false, false, marks);
            if (next != Next.NOTHING) {
                ask(ai, t, picture, true, next == Next.BIGGER_WITH_DOUBT, marks);
            }
        } catch (RuntimeException e) {   // storage or the database: later
            log.warn("Page check {} failed: {}", t.check().id(), e.getClass().getSimpleName());
            checks.failed(t, now().plus(CardCheckJob.wait(t.failures() + 1)));
        }
    }

    /** @param marks more corner marks of QR codes than we read: not fine on the AI's word alone */
    private Next ask(CardChecker ai, Taken t, byte[] picture, boolean second, boolean doubt, boolean marks) {
        Optional<CardCheckBudget.Held> held = budget.hold(second);
        if (held.isEmpty()) {
            Instant again = now().plus(CardCheckJob.LIMIT_AGAIN);
            checks.wait(t, again.isBefore(tomorrow()) ? again : tomorrow());
            return Next.NOTHING;
        }
        CardChecker.Report said;
        try {
            said = t.check().words() ? ai.check(second, null, t.words()) : ai.checkWork(second, picture);
        } catch (CardChecker.NoAnswerException e) {
            budget.noAnswer(held.get(), e.maybeBilled());
            if (e.problem() != null) {
                budget.problem(e.problem());
            }
            checks.failed(t, now().plus(CardCheckJob.wait(t.failures() + 1)));
            return Next.NOTHING;
        } catch (CardChecker.UnusableException e) {
            budget.settle(held.get(), e.inputTokens(), e.outputTokens());
            if (!second) {
                return checks.toSecond(t, e.declined()) || e.declined() ? Next.bigger(e.declined()) : Next.NOTHING;
            }
            if (e.declined() && picture != null) {
                lock(t, By.SECOND, CardRefusal.UNSURE, WhyLocked.NO_LOOK);
            } else if (t.unusable() + 1 >= CardCheckJob.MAX_UNUSABLE) {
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
        CardCheckRules.Outcome o = CardCheckRules.decide(said.facts(), t.salonName(), t.words(), second, doubt);
        switch (o.answer()) {
            case PASS -> {
                if (marks) {
                    checks.toPerson(t, WhyPerson.QR_CODE, now());
                } else if (o.madeWithAi()) {
                    verdicts.refused(t, by, CardRefusal.MADE_WITH_AI);
                } else if (said.facts().child()) {
                    checks.toPerson(t, WhyPerson.CHILD_SEEN, now());   // nobody sees it until a person has looked
                } else {
                    verdicts.passed(t, by);
                }
            }
            case REFUSE -> {
                if (o.child()) {
                    lock(t, by, o.reason(), WhyLocked.CHILD);
                } else {
                    verdicts.refused(t, by, o.reason());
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

    /** Refused like any other for the owner; nobody gets a link to it any more, and the super admins get an email. */
    private void lock(Taken t, By by, CardRefusal reason, WhyLocked why) {
        if (verdicts.locked(t, by, reason, why)) {
            budget.lockedEmail(LockedKind.WORK, why, t.file());
        }
    }

    private Instant tomorrow() {
        return LocalDate.ofInstant(clock.instant(), SalonTime.ZONE).plusDays(1).atStartOfDay(SalonTime.ZONE).toInstant();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

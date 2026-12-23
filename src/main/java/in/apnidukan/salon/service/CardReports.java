package in.apnidukan.salon.service;

import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.LockScreenName;
import in.apnidukan.common.notify.TeamEmails;
import in.apnidukan.common.notify.TeamWork;
import in.apnidukan.salon.repo.CardCheckStore;
import in.apnidukan.salon.repo.CardHideStore;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Tells our team when a customer told us about a salon's card, whatever the reason they chose, and when a picture or words wait for a person. A
 * report is also a ticket in the support chat, told to whoever holds it or the super admins ("Asha wrote in ticket..."); but
 * that says nothing of a picture that must go, and nothing to someone without the admin website's notifications. So:
 * <ul>
 *   <li>each support person and super admin gets a notification of its own on the admin website ({@link TeamWork});</li>
 *   <li>the super admins get an email within a minute, at any hour;</li>
 *   <li>and a card may hide by itself until they have looked (CardHides).</li>
 * </ul>
 * Never who told us, nor what they wrote.
 */
@Component
public class CardReports implements TeamWork {

    static final String REPORTED = "TEAM_CARD_REPORTED";
    static final String DECIDE = "TEAM_CARD_CHECK";
    private static final int NAME = 40;
    /** Far more than there ever are: no flood of reports may push one out. */
    private static final int MOST = 5_000;
    private static final Logger log = LoggerFactory.getLogger(CardReports.class);

    private final SalonOwnCardStore cards;
    private final CardSendStore sends;
    private final CardCheckStore checks;
    private final CardHides hides;
    private final UserDirectory users;
    private final TeamEmails emails;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean jobs;

    CardReports(SalonOwnCardStore cards, CardSendStore sends, CardCheckStore checks, CardHides hides, UserDirectory users, TeamEmails emails,
                JobLeases leases, Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.cards = cards;
        this.sends = sends;
        this.checks = checks;
        this.hides = hides;
        this.users = users;
        this.emails = emails;
        this.leases = leases;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 55_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("card-reports", Duration.ofMinutes(5), () -> {
                hide();
                email();
            });
        }
    }

    /** Cards nobody should see until our team has looked. One that can't be hidden now doesn't hold up the others. */
    public void hide() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        for (CardHideStore.Due card : hides.due(now)) {
            try {
                hides.hide(card, now);
            } catch (RuntimeException e) {
                log.warn("Card {} not hidden, tried again in a minute: {}", card.cardId(), e.getClass().getSimpleName());
            }
        }
    }

    /** One email for all that came since the last; taken first, so a server beside this one sends none. */
    public void email() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        CardSendStore.Untold reports = sends.takeUntold(now);
        int all = reports.notRight() + reports.others();
        if (all == 0) {
            return;
        }
        boolean told = false;
        try {
            told = emails.toSuperAdmins(reports.notRight() > 0 ? "Clozest: a customer says a salon's card isn't right to show"
                            : "Clozest: a customer told us about a salon's card",
                    (all == 1 ? "One new report" : all + " new reports") + ", " + reports.notRight() + " of them that a card "
                            + "isn't right to show. The others may say so in their own words: read them in Support. Look now, "
                            + "on the admin website, Salon "
                            + "cards, Reported, and take the card off if it is so. A nude or changed picture of the person "
                            + "who complains must be gone within 2 hours. If it may show a child, lock it: don't open, send "
                            + "or delete it, and follow the written procedure.").done();
        } catch (RuntimeException e) {
            log.warn("Card report email not sent: {}", e.getClass().getSimpleName());
        }
        if (!told) {
            sends.untold(now);
        }
    }

    @Override
    public Set<String> kinds() {
        return Set.of(REPORTED, DECIDE);
    }

    @Override
    public List<Item> waiting(Team team, Instant now) {
        Set<UUID> people = new HashSet<>(users.supportStaff());
        people.addAll(team.superAdmins());
        people.retainAll(team.everyone());
        List<Item> out = new ArrayList<>();
        if (people.isEmpty()) {
            return out;
        }
        for (SalonOwnCardStore.Seen s : cards.reported(0, MOST)) {
            String salon = LockScreenName.of(s.salonName(), NAME, "a salon");
            add(out, people, REPORTED, s.card().id(), s.since(), "A customer told us about a card",
                    "It is a card of " + salon + ". Look at it now.", "/salon-cards");
        }
        for (CardCheckStore.Waiting w : checks.waitingForTeam(CardCheckDesk.LISTED)) {
            add(out, people, DECIDE, w.checkId(), w.since(), "A card to decide",
                    LockScreenName.of(w.salonName(), NAME, "A salon") + " waits for a person to look at its card.",
                    "/salon-cards/checks");
        }
        return out;
    }

    /** Told once for each time it comes: a card reported again is told again. */
    private static void add(List<Item> out, Set<UUID> people, String kind, UUID item, Instant since, String title, String body,
                            String url) {
        long mark = since.toEpochMilli();
        people.forEach(p -> out.add(new Item(p, kind, item.toString(), mark, mark - 1, false, title, body, url)));
    }

    @Override
    public Summary summary(String kind, int many) {
        return REPORTED.equals(kind) ? new Summary("Customers told us about cards", many + " cards to look at now.", "/salon-cards")
                : new Summary("Cards to decide", many + " cards wait for a person.", "/salon-cards/checks");
    }
}

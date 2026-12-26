package in.apnidukan.salon.service;

import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.notify.LockScreenName;
import in.apnidukan.common.notify.TeamWork;
import in.apnidukan.salon.repo.PageCheckStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Tells each support person and super admin, on the admin website, what of salons' pages waits for a person ("Salon checks").
 * Never who told us something, nor any words.
 */
@Component
public class SalonPageTeamWork implements TeamWork {

    static final String CHECK = "TEAM_PAGE_CHECK";
    private static final int NAME = 40;
    private static final String PAGE = "/salon-checks";

    private final PageCheckStore checks;
    private final UserDirectory users;

    SalonPageTeamWork(PageCheckStore checks, UserDirectory users) {
        this.checks = checks;
        this.users = users;
    }

    @Override
    public Set<String> kinds() {
        return Set.of(CHECK);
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
        for (PageCheckStore.Waiting w : checks.waitingForTeam(SalonPageDesk.LISTED)) {
            add(out, people, CHECK, w.checkId(), w.since(), "A salon's page to decide",
                    LockScreenName.of(w.salonName(), NAME, "A salon") + " waits for a person to look at its page.");
        }
        return out;
    }

    /** Told once for each time it comes. */
    private static void add(List<Item> out, Set<UUID> people, String kind, UUID item, Instant since, String title, String body) {
        long mark = since.toEpochMilli();
        people.forEach(p -> out.add(new Item(p, kind, item.toString(), mark, mark - 1, false, title, body, PAGE)));
    }

    @Override
    public Summary summary(String kind, int many) {
        return new Summary("Salons' pages to decide", many + " wait for a person.", PAGE);
    }
}

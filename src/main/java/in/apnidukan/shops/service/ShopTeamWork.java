package in.apnidukan.shops.service;

import in.apnidukan.common.notify.LockScreenName;
import in.apnidukan.common.notify.TeamWork;
import in.apnidukan.shops.repo.ShopReviewStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Businesses waiting to be checked, for the admin website's notifications: sent for approval, or a live one whose photos
 * or details were sent again. Told to whoever it is assigned to, or the super admins while nobody has it.
 */
@Component
public class ShopTeamWork implements TeamWork {

    static final String CHECK = "TEAM_SHOP_CHECK";
    /** The longest name on a lock screen. */
    static final int NAME = 40;

    private final ShopReviewStore store;

    public ShopTeamWork(ShopReviewStore store) {
        this.store = store;
    }

    @Override
    public Set<String> kinds() {
        return Set.of(CHECK);
    }

    @Override
    public List<Item> waiting(Team team, Instant now) {
        return store.toCheck(team.everyone(), !team.superAdmins().isEmpty()).stream().flatMap(s -> {
            String body = s.again() ? LockScreenName.of(s.name(), NAME, "A business") + " sent something again to check."
                    : LockScreenName.of(s.name(), NAME, "A new business") + " waits for approval.";
            return (s.assigneeId() != null ? Stream.of(s.assigneeId()) : team.superAdmins().stream())
                    .map(userId -> new Item(userId, CHECK, s.id().toString(), s.since().toEpochMilli(),
                            s.since().toEpochMilli() - 1, false, "To check", body, "/shops/" + s.id()));
        }).toList();
    }

    @Override
    public Summary summary(String kind, int many) {
        return new Summary("To check", many + " businesses wait to be checked.", "/shops");
    }
}

package in.apnidukan.shops.service;

import in.apnidukan.common.notify.TeamWork;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Payments a person has to look at, for the super admins' notifications on the admin website: refunds not going through,
 * AutoPay cancels not confirmed, the By hand list. One each, told again only when there are more than they were told.
 */
@Component
public class PaymentTeamWork implements TeamWork {

    static final String REFUNDS = "TEAM_REFUNDS";
    static final String BY_HAND = "TEAM_BY_HAND";

    private final SubscriptionAdmin payments;

    public PaymentTeamWork(SubscriptionAdmin payments) {
        this.payments = payments;
    }

    @Override
    public Set<String> kinds() {
        return Set.of(REFUNDS, BY_HAND);
    }

    @Override
    public List<Item> waiting(Team team, Instant now) {
        if (team.superAdmins().isEmpty()) {
            return List.of();
        }
        SubscriptionAdmin.Waiting w = payments.waitingNow();
        long refunds = w.failingRefunds() + w.cancelsStuck();
        List<Item> out = new ArrayList<>();
        team.superAdmins().forEach(userId -> {
            if (refunds > 0) {
                out.add(new Item(userId, REFUNDS, "all", refunds, Long.MAX_VALUE, false, "Refunds need a look",
                        refunds + (refunds == 1 ? " refund or cancel isn't" : " refunds or cancels aren't")
                                + " going through.", "/payments/refunds"));
            }
            if (w.byHand() > 0) {
                out.add(new Item(userId, BY_HAND, "all", w.byHand(), Long.MAX_VALUE, false, "Payments by hand",
                        w.byHand() + (w.byHand() == 1 ? " payment needs" : " payments need") + " a person.",
                        "/payments/by-hand"));
            }
        });
        return out;
    }

    @Override
    public Summary summary(String kind, int many) {
        return new Summary("Payments need a look", "Refunds or payments wait for you.", "/payments/by-hand");
    }
}

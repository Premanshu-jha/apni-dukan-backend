package in.apnidukan.shops.service;

import in.apnidukan.common.context.SalonFacts;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.shops.domain.ShopEventType;
import in.apnidukan.shops.repo.FreeDaysStore;
import in.apnidukan.shops.repo.FreeDaysStore.Given;
import in.apnidukan.shops.repo.ShopReviewStore;
import in.apnidukan.shops.repo.SubscriptionStore;
import in.apnidukan.shops.repo.SubscriptionStore.Row;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * "Give 30 more free days": a super admin, once a salon, for one that Clozest brought no new customer in its trial; with a second reason
 * also for another. It moves the trial's end and nothing else, so everything that follows it (Pro's features, the messages before
 * the end, being hidden) follows the new one.
 *
 * <p>AutoPay approved in the trial charges on the day it was approved for, which Razorpay doesn't let us move: it is stopped in the same
 * step (asked for by {@code stopAutoPay}), and the owner sets it up again.
 */
@Service
public class FreeDays {

    /**
     * @param newCustomers who booked for the first time through Clozest and came, as on the owner's Dashboard
     * @param until        when the trial would end
     * @param autoPay      it is approved and must stop
     * @param blocked      why they can't be given; null: they can
     * @param given        once they were
     */
    public record View(int newCustomers, Instant trialEndsAt, Instant until, boolean autoPay, String blocked, GivenView given) {
    }

    public record GivenView(Instant at, String by, String reason, String overrideReason, int newCustomers, Instant until) {
    }

    private final ShopAssignments assignments;
    private final SubscriptionStore subscriptions;
    private final SubscriptionService service;
    private final FreeDaysStore store;
    private final SalonFacts salons;
    private final ShopReviewStore review;
    private final UserDirectory users;
    private final Clock clock;

    public FreeDays(ShopAssignments assignments, SubscriptionStore subscriptions, SubscriptionService service, FreeDaysStore store,
                    @Lazy SalonFacts salons, ShopReviewStore review, UserDirectory users, Clock clock) {
        this.assignments = assignments;
        this.subscriptions = subscriptions;
        this.service = service;
        this.store = store;
        this.salons = salons;
        this.review = review;
        this.users = users;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public View look(UUID adminId, UUID shopId) {
        assignments.requireSuperAdmin(adminId);
        return view(shopId, subscriptions.find(shopId).orElseThrow(SubscriptionService::notStarted), now());
    }

    /**
     * 409 HAS_NEW_CUSTOMERS without a second reason when there are any, counted again now; 409 AUTOPAY_ON without {@code stopAutoPay};
     * 409 ALREADY_GIVEN, ALREADY_PAID, PAYMENT_ON_ITS_WAY, SALON_CLOSED. The subscription's row is held, as payments and the
     * owner's own taps hold it, so they come before this or after it.
     */
    @Transactional
    public View give(UUID adminId, UUID shopId, String reason, String overrideReason, boolean stopAutoPay) {
        assignments.requireSuperAdmin(adminId);
        String why = SubscriptionAdmin.reason("reason", reason);
        String whyStill = overrideReason == null || overrideReason.isBlank() ? null : SubscriptionAdmin.reason("overrideReason", overrideReason);
        Row row = subscriptions.lock(shopId).orElseThrow(SubscriptionService::notStarted);
        Instant now = now();
        String blocked = blocked(shopId, row, now);
        if (blocked != null) {
            throw refused(blocked);
        }
        int newCustomers = salons.firstOnlineCustomers(shopId);
        if (newCustomers > 0 && whyStill == null) {
            throw new ApiException(HttpStatus.CONFLICT, "HAS_NEW_CUSTOMERS", "Clozest brought this salon new customers. Say why it gets free "
                    + "days all the same.", Map.of("newCustomers", newCustomers));
        }
        boolean autoPay = autoPay(row);
        if (autoPay && !stopAutoPay) {
            throw new ApiException(HttpStatus.CONFLICT, "AUTOPAY_ON", "AutoPay would take the first payment on the old day. It has to stop, and "
                    + "the owner sets it up again.");
        }
        Instant until = until(row, now);
        Given g = new Given(now, adminId, why, newCustomers == 0 ? null : whyStill, newCustomers, row.trialEndsAt(), until);
        if (!store.save(shopId, g)) {
            throw refused("ALREADY_GIVEN");   // can't happen while the row is held
        }
        service.extendTrial(row, until, now);
        String day = SubscriptionService.day(until);
        service.tell(shopId, "SUBSCRIPTION_FREE_DAYS", "30 more free days", "Your free trial now ends on " + day + ". " + (autoPay
                        ? "We stopped your AutoPay, so nothing is taken before then. Set it up again under Subscription when you want to go on."
                        : "Nothing to pay before then."), now, Text.of(autoPay ? "SUBSCRIPTION_FREE_DAYS_AUTOPAY" : "SUBSCRIPTION_FREE_DAYS",
                Map.of("day", SubscriptionService.dayValue(until))));
        String line = "30 more free days given by a super admin, to " + day + ": " + why + ". New customers through Clozest: " + newCustomers
                + (g.overrideReason() == null ? "" : ". Given all the same: " + g.overrideReason()) + (autoPay ? ". AutoPay stopped" : "");
        review.addEvent(shopId, now, adminId, true, ShopEventType.NOTE, null, line.length() <= 500 ? line : line.substring(0, 500), List.of());
        return view(shopId, subscriptions.find(shopId).orElseThrow(), now);
    }

    private View view(UUID shopId, Row row, Instant now) {
        Given g = store.of(shopId).orElse(null);
        Person by = g == null ? null : users.find(List.of(g.by())).get(g.by());
        return new View(salons.firstOnlineCustomers(shopId), row.trialEndsAt(), until(row, now), autoPay(row), blocked(shopId, row, now),
                g == null ? null : new GivenView(g.at(), by == null ? null : by.name(), g.reason(), g.overrideReason(), g.newCustomers(), g.until()));
    }

    /** From its end; 30 full days from now when that is over. */
    private static Instant until(Row row, Instant now) {
        return (row.trialEndsAt().isAfter(now) ? row.trialEndsAt() : now).plus(SubscriptionService.TRIAL);
    }

    /** Approved, whatever became of its first charge since. */
    private static boolean autoPay(Row row) {
        return SubscriptionService.live(row) && !"CREATED".equals(row.razorpayStatus());
    }

    private String blocked(UUID shopId, Row row, Instant now) {
        if (store.of(shopId).isPresent()) {
            return "ALREADY_GIVEN";
        }
        if (row.paidUntil() != null || row.playToken() != null) {
            return "ALREADY_PAID";
        }
        if (!now.isBefore(row.accessUntil()) && row.autoPayOn(now)) {
            return "PAYMENT_ON_ITS_WAY";
        }
        return subscriptions.closedOrOwnerGone(shopId) ? "SALON_CLOSED" : null;
    }

    private static ApiException refused(String code) {
        return new ApiException(HttpStatus.CONFLICT, code, switch (code) {
            case "ALREADY_GIVEN" -> "This salon had its 30 more free days.";
            case "ALREADY_PAID" -> "This salon has paid for a month already.";
            case "PAYMENT_ON_ITS_WAY" -> "AutoPay's first payment is due now. Look again tomorrow.";
            default -> "This salon is closed.";
        });
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

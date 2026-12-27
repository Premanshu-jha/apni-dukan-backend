package in.apnidukan.salon.service;

import in.apnidukan.salon.domain.SalonPlan;
import in.apnidukan.salon.repo.SalonPlanStore;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the salon's plan in effect gives it (SalonPlanStore: its subscription's plan; the trial is Pro): Start keeps
 * today's features and the walk-in thank-you on WhatsApp (every plan), Grow adds come-back reminders and birthday
 * wishes in the app, own-gap reminders, Barbers' week and leave requests,
 * Pro adds loyalty, the offer results, the Monday summary and priority support. No switch: a feature is on wherever
 * the plan has it. Each call reads the plan; jobs use {@link #cache} for a round.
 */
@Component
public class SalonFeatures {

    private final SalonPlanStore plans;

    public SalonFeatures(SalonPlanStore plans) {
        this.plans = plans;
    }

    public SalonPlan plan(UUID shopId) {
        return plans.planOf(shopId).orElse(SalonPlan.START);
    }

    public boolean grow(UUID shopId) {
        return plan(shopId).includes(SalonPlan.GROW);
    }

    public boolean pro(UUID shopId) {
        return plan(shopId).includes(SalonPlan.PRO);
    }

    /**
     * When the salon's plan stopped being Pro (its subscription's own moment: Neha's 3a), never after {@code now};
     * {@code now} when its subscription can't say (the moment it was noticed).
     */
    public java.time.Instant proEndedAt(UUID shopId, java.time.Instant now) {
        return plans.proEndedAt(shopId).filter(t -> !t.isAfter(now)).orElse(now);
    }

    /** In or after a free trial without a payment yet: when customers stop finding the salon unless it pays; else empty. */
    public java.util.Optional<java.time.Instant> hiddenUnlessPaid(UUID shopId) {
        return plans.hiddenUnlessPaid(shopId);
    }

    /** The salons' plans for one round of a job (each read once). */
    public Cache cache() {
        return new Cache();
    }

    /** Not thread-safe: one round's. */
    public final class Cache {
        private final Map<UUID, SalonPlan> seen = new HashMap<>();

        public SalonPlan plan(UUID shopId) {
            return seen.computeIfAbsent(shopId, SalonFeatures.this::plan);
        }

        /** Reads the plans of these salons not read yet in one go (SalonPlanStore.plansOf), for a job's batch. */
        public void load(java.util.Collection<UUID> shopIds) {
            List<UUID> missing = shopIds.stream().distinct().filter(id -> !seen.containsKey(id)).toList();
            if (missing.isEmpty()) {
                return;
            }
            Map<UUID, SalonPlan> found = plans.plansOf(missing);
            for (UUID id : missing) {
                seen.put(id, found.getOrDefault(id, SalonPlan.START));
            }
        }

        public boolean grow(UUID shopId) {
            return plan(shopId).includes(SalonPlan.GROW);
        }

        public boolean pro(UUID shopId) {
            return plan(shopId).includes(SalonPlan.PRO);
        }
    }
}

package in.apnidukan.salon.service;

import in.apnidukan.salon.domain.SalonPlan;
import in.apnidukan.salon.repo.SalonPlanStore;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the salon's plan in effect gives it (SalonPlanStore: its subscription's plan; the trial is Grow): Start keeps
 * today's features, Grow adds the walk-in WhatsApp, birthdays, own-gap reminders, Barbers' week and leave requests,
 * Pro adds loyalty, the offer results, the Monday summary and priority support. No switch: a feature is on wherever
 * the plan has it. Each call reads the plan; jobs use {@link #cache} for a round.
 */
@Component
public class SalonFeatures {

    /** WhatsApp messages a month (India time) per salon: Grow 150, Pro 300 (decided 17 Dec 2026). */
    public static final int GROW_CAP = 150;
    public static final int PRO_CAP = 300;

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

    /** The salon's WhatsApp messages a month: 0 on Start. */
    public static int cap(SalonPlan plan) {
        return plan.includes(SalonPlan.PRO) ? PRO_CAP : plan.includes(SalonPlan.GROW) ? GROW_CAP : 0;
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

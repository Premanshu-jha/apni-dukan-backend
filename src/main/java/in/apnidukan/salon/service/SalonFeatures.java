package in.apnidukan.salon.service;

import in.apnidukan.salon.domain.SalonPlan;
import in.apnidukan.salon.repo.SalonPlanStore;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the salon's plan in effect gives it (SalonPlanStore: its subscription's plan; the trial is Pro, with Grow's
 * WhatsApp cap: {@link #cap(UUID)}): Start keeps
 * today's features, Grow adds the walk-in WhatsApp, birthdays, own-gap reminders, Barbers' week and leave requests,
 * Pro adds loyalty, the offer results, the Monday summary and priority support. No switch: a feature is on wherever
 * the plan has it. Each call reads the plan; jobs use {@link #cache} for a round.
 */
@Component
public class SalonFeatures {

    /** WhatsApp messages a month (India time) per salon: Grow 150, Pro 300 (decided 17 Dec 2026). */
    public static final int GROW_CAP = 150;
    public static final int PRO_CAP = 300;
    /** The free trial's: Grow's, though the trial has everything else in Pro (Premanshu, 18 Dec 2026). */
    public static final int TRIAL_CAP = GROW_CAP;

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

    /** The salon's WhatsApp messages a month now: its plan's, except the free trial's Grow cap (Pro's features). */
    public int cap(UUID shopId) {
        return capNow(shopId, plan(shopId));
    }

    /**
     * The one rule for cap(UUID) and Cache.cap: the subscription's own cap (PlanRules.whatsAppCap, which the plans
     * view shows too: the trial's 150 on Pro in the free trial; Sneha's A2), else, before approval, {@code plan}'s.
     */
    private int capNow(UUID shopId, SalonPlan plan) {
        return plans.whatsAppCap(shopId).orElseGet(() -> cap(plan));
    }

    /**
     * When the salon's plan stopped being Pro (its subscription's own moment: Neha's 3a), never after {@code now};
     * {@code now} when its subscription can't say (the moment it was noticed).
     */
    public java.time.Instant proEndedAt(UUID shopId, java.time.Instant now) {
        return plans.proEndedAt(shopId).filter(t -> !t.isAfter(now)).orElse(now);
    }

    /** The salons' plans for one round of a job (each read once). */
    public Cache cache() {
        return new Cache();
    }

    /** Not thread-safe: one round's. */
    public final class Cache {
        private final Map<UUID, SalonPlan> seen = new HashMap<>();
        private final Map<UUID, Integer> caps = new HashMap<>();

        public SalonPlan plan(UUID shopId) {
            return seen.computeIfAbsent(shopId, SalonFeatures.this::plan);
        }

        /** The salon's WhatsApp cap now, as SalonFeatures.cap(UUID) (each salon read once). */
        public int cap(UUID shopId) {
            Integer known = caps.get(shopId);
            if (known != null) {
                return known;
            }
            int cap = capNow(shopId, plan(shopId));
            caps.put(shopId, cap);
            return cap;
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

package in.apnidukan.shops.service;

import in.apnidukan.shops.domain.Plan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which plans are on sale, and their Razorpay plans and Google Play products (see "Plans" in the README). Each plan
 * is offered on the website once its Razorpay plan id is set (RAZORPAY_PLAN_ID_START, _GROW, _PRO), and in the Play
 * Store app once its Google Play product is set (GOOGLE_PLAY_PRODUCT_ID_START, _GROW, _PRO). A plan whose id is
 * missing is simply not offered: nothing fails.
 * The prices are the plans' own ({@link Plan#priceRupees}): the Razorpay plans and Play products must be made at
 * exactly those prices (Razorpay and Google charge what their plan says).
 */
@Component
public class PlanCatalog {

    private static final Logger log = LoggerFactory.getLogger(PlanCatalog.class);

    private final Map<Plan, String> razorpayPlans;
    private final Map<Plan, String> products;
    /** Plans whose Razorpay plan was found wrong (PlanCheck) or shares its id with another: never offered. */
    private final Set<Plan> wrong = ConcurrentHashMap.newKeySet();

    public PlanCatalog(@Value("${app.razorpay.plan-id-start:}") String razorpayStart,
                       @Value("${app.razorpay.plan-id-grow:}") String razorpayGrow,
                       @Value("${app.razorpay.plan-id-pro:}") String razorpayPro,
                       @Value("${app.google-play.product-id-start:}") String productStart,
                       @Value("${app.google-play.product-id-grow:}") String productGrow,
                       @Value("${app.google-play.product-id-pro:}") String productPro) {
        this.razorpayPlans = ids(razorpayStart, razorpayGrow, razorpayPro);
        this.products = ids(productStart, productGrow, productPro);
        for (Map.Entry<Plan, String> a : razorpayPlans.entrySet()) {
            for (Map.Entry<Plan, String> b : razorpayPlans.entrySet()) {
                if (a.getKey() != b.getKey() && a.getValue().equals(b.getValue())) {
                    wrong.add(a.getKey());
                }
            }
        }
        if (!wrong.isEmpty()) {
            log.error("RAZORPAY_PLAN_ID_START, _GROW and _PRO must be three different plans: {} not offered", wrong);
        }
    }

    /** PlanCheck found the plan's Razorpay plan wrong (price, period): not offered from now on. */
    void markWrong(Plan plan) {
        wrong.add(plan);
    }

    private static Map<Plan, String> ids(String start, String grow, String pro) {
        Map<Plan, String> m = new EnumMap<>(Plan.class);
        put(m, Plan.START, start);
        put(m, Plan.GROW, grow);
        put(m, Plan.PRO, pro);
        return Collections.unmodifiableMap(m);
    }

    private static void put(Map<Plan, String> m, Plan p, String id) {
        if (id != null && !id.isBlank()) {
            m.put(p, id.strip());
        }
    }

    /** The plan is offered on the website (its Razorpay plan id is set). */
    public boolean offered(Plan plan) {
        return razorpayPlans.containsKey(plan) && !wrong.contains(plan);
    }

    /** Some plan is offered on the website. */
    public boolean anyOffered() {
        for (Plan p : Plan.values()) {
            if (offered(p)) {
                return true;
            }
        }
        return false;
    }

    /** The Razorpay plan to subscribe to: the plan's own (null: the trial's). */
    public String razorpayPlan(Plan plan) {
        return razorpayPlans.getOrDefault(plan == null ? Plan.DEFAULT : plan, "");
    }

    /** The plan of a Razorpay plan id (from a webhook's subscription); empty for an unknown one. */
    public Optional<Plan> planOfRazorpay(String razorpayPlanId) {
        return find(razorpayPlans, razorpayPlanId);
    }

    /** The monthly price: the plan's (null: Grow, Plan.DEFAULT). */
    public int price(Plan plan) {
        return (plan == null ? Plan.DEFAULT : plan).priceRupees();
    }

    /** The plans offered on the website and their prices, cheapest first. */
    public Map<String, Integer> prices() {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (Plan p : Plan.values()) {
            if (offered(p)) {
                m.put(p.name(), p.priceRupees());
            }
        }
        return m;
    }

    /** The cheapest plan offered on the website, for "from ₹499 a month" (the trial's plan if none is). */
    public Plan cheapest() {
        for (Plan p : Plan.values()) {
            if (offered(p)) {
                return p;
            }
        }
        return Plan.DEFAULT;
    }

    // ---------- Google Play ----------

    /** The plans' Google Play products, for the Play Store app; empty when none is set. */
    public Map<String, String> playProducts() {
        Map<String, String> m = new LinkedHashMap<>();
        products.forEach((p, id) -> m.put(p.name(), id));
        return m;
    }

    /** The Google Play products a salon may buy: the three plans'. */
    public Set<String> ourProducts() {
        return new LinkedHashSet<>(products.values());
    }

    /** The plan of a Google Play product; empty for one that isn't ours. */
    public Optional<Plan> planOfProduct(String productId) {
        return find(products, productId);
    }

    private static Optional<Plan> find(Map<Plan, String> ids, String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        for (Map.Entry<Plan, String> e : ids.entrySet()) {
            if (e.getValue().equals(id)) {
                return Optional.of(e.getKey());
            }
        }
        return Optional.empty();
    }
}

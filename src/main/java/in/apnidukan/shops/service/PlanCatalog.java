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
 * Which plans are on sale, and their Razorpay plans and Google Play products (see "Plans" in the README).
 * <ul>
 *   <li>Off (app.plans.enabled, PLANS_ENABLED, false by default): everything is as before the plans: one Razorpay
 *       plan (RAZORPAY_PLAN_ID) and one Google Play product (GOOGLE_PLAY_PRODUCT_ID) at the single price
 *       (app.subscriptions.price-rupees, ₹500), no plan anywhere.</li>
 *   <li>On: each plan is offered on the website once its Razorpay plan id is set (RAZORPAY_PLAN_ID_START, _GROW,
 *       _PRO), and in the Play Store app once its Google Play product is set (GOOGLE_PLAY_PRODUCT_ID_START, _GROW,
 *       _PRO). A plan whose id is missing is simply not offered: nothing fails.</li>
 * </ul>
 * The prices are the plans' own ({@link Plan#priceRupees}): the Razorpay plans and Play products must be made at
 * exactly those prices (Razorpay and Google charge what their plan says).
 */
@Component
public class PlanCatalog {

    private static final Logger log = LoggerFactory.getLogger(PlanCatalog.class);

    private final boolean enabled;
    private final int legacyPrice;
    private final String legacyRazorpayPlan;
    private final String legacyProduct;
    private final Map<Plan, String> razorpayPlans;
    private final Map<Plan, String> products;
    private final boolean upfrontOnUpi;
    /** Plans whose Razorpay plan was found wrong (PlanCheck) or shares its id with another: never offered. */
    private final Set<Plan> wrong = ConcurrentHashMap.newKeySet();

    public PlanCatalog(@Value("${app.plans.enabled:false}") boolean enabled,
                       @Value("${app.subscriptions.price-rupees:500}") int legacyPrice,
                       @Value("${app.razorpay.plan-id:}") String legacyRazorpayPlan,
                       @Value("${app.razorpay.plan-id-start:}") String razorpayStart,
                       @Value("${app.razorpay.plan-id-grow:}") String razorpayGrow,
                       @Value("${app.razorpay.plan-id-pro:}") String razorpayPro,
                       @Value("${app.google-play.product-id:}") String legacyProduct,
                       @Value("${app.google-play.product-id-start:}") String productStart,
                       @Value("${app.google-play.product-id-grow:}") String productGrow,
                       @Value("${app.google-play.product-id-pro:}") String productPro,
                       @Value("${app.plans.upi-upfront:false}") boolean upfrontOnUpi) {
        this.enabled = enabled;
        this.legacyPrice = legacyPrice;
        this.legacyRazorpayPlan = legacyRazorpayPlan.strip();
        this.legacyProduct = legacyProduct.strip();
        this.razorpayPlans = ids(razorpayStart, razorpayGrow, razorpayPro);
        this.products = ids(productStart, productGrow, productPro);
        this.upfrontOnUpi = upfrontOnUpi;
        for (Map.Entry<Plan, String> a : razorpayPlans.entrySet()) {
            for (Map.Entry<Plan, String> b : razorpayPlans.entrySet()) {
                if (a.getKey() != b.getKey() && a.getValue().equals(b.getValue())) {
                    wrong.add(a.getKey());
                }
            }
        }
        if (enabled && !wrong.isEmpty()) {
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

    /** The three plans are on (PLANS_ENABLED). */
    public boolean enabled() {
        return enabled;
    }

    /**
     * Ticket #22411531 with Razorpay: whether a UPI AutoPay's first approval may take an upfront amount (the upgrade's
     * difference) in the same approval. Off (the default): an upgrade is two steps, the difference as a one-off
     * payment, then the new AutoPay.
     */
    public boolean upfrontOnUpi() {
        return enabled && upfrontOnUpi;
    }

    /** The plan is offered on the website (its Razorpay plan id is set). */
    public boolean offered(Plan plan) {
        return enabled && razorpayPlans.containsKey(plan) && !wrong.contains(plan);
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

    /**
     * The Razorpay plan to subscribe to: with the plans off, the single plan of before; on, the plan's own (null: the
     * trial's). Nothing is ever sold at the single price once the plans are on.
     */
    public String razorpayPlan(Plan plan) {
        return !enabled ? legacyRazorpayPlan : razorpayPlans.getOrDefault(plan == null ? Plan.TRIAL : plan, "");
    }

    /** The plan of a Razorpay plan id (from a webhook's subscription); empty for the old single plan or an unknown. */
    public Optional<Plan> planOfRazorpay(String razorpayPlanId) {
        return find(razorpayPlans, razorpayPlanId);
    }

    /**
     * The monthly price: with the plans off, the single price (app.subscriptions.price-rupees); on, the plan's (null:
     * the trial's, Grow). No salon pays the single price once the plans are on.
     */
    public int price(Plan plan) {
        return !enabled ? legacyPrice : (plan == null ? Plan.TRIAL : plan).priceRupees();
    }

    /** The plans offered on the website and their prices, cheapest first (empty with the plans off). */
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
        return Plan.TRIAL;
    }

    // ---------- Google Play ----------

    /** The plans' Google Play products (plans on), for the Play Store app; empty when none is set. */
    public Map<String, String> playProducts() {
        Map<String, String> m = new LinkedHashMap<>();
        if (enabled) {
            products.forEach((p, id) -> m.put(p.name(), id));
        }
        return m;
    }

    /** The Google Play products a salon may buy: the single one of before (plans off), or the three plans' (on). */
    public Set<String> ourProducts() {
        Set<String> s = new LinkedHashSet<>();
        if (enabled) {
            s.addAll(products.values());
        } else if (!legacyProduct.isBlank()) {
            s.add(legacyProduct);
        }
        return s;
    }

    /** The plan of a Google Play product; empty for the single product of before or one that isn't ours. */
    public Optional<Plan> planOfProduct(String productId) {
        return enabled ? find(products, productId) : Optional.empty();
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

package in.apnidukan.shops.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.shops.domain.Plan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Each plan's Razorpay plan is checked before anything is sold on it (plans on): monthly, every 1 month, in rupees, at
 * exactly the plan's price. A wrong one is never offered (PlanCatalog) and is logged as an ERROR; a right one is
 * checked once per server. Checked at the first checkout or change on that plan (outside any transaction), and every
 * 10 minutes until all are. Google Play's base-plan prices aren't checked here (Google charges its own price; the
 * ledger records what Google took).
 */
@Component
public class PlanCheck {

    private static final Logger log = LoggerFactory.getLogger(PlanCheck.class);

    private final RazorpayGateway razorpay;
    private final PlanCatalog catalog;
    private final Set<Plan> right = ConcurrentHashMap.newKeySet();

    public PlanCheck(RazorpayGateway razorpay, PlanCatalog catalog) {
        this.razorpay = razorpay;
        this.catalog = catalog;
    }

    /**
     * The plan may be sold: its Razorpay plan checked (now, if not yet). 409 PLAN_NOT_OFFERED when it is wrong or not
     * set; 503 PAYMENTS_UNAVAILABLE when Razorpay doesn't answer (tried again next time).
     */
    public void require(Plan plan) {
        if (!catalog.offered(plan)) {
            throw notOffered();
        }
        if (right.contains(plan)) {
            return;
        }
        String id = catalog.razorpayPlan(plan);
        RazorpayGateway.RazorpayPlan p;
        try {
            p = razorpay.plan(id);
        } catch (RazorpayGateway.UnknownToRazorpay e) {
            p = null;
        }
        if (p != null && "monthly".equals(p.period()) && p.interval() == 1 && "INR".equals(p.currency())
                && p.amountPaise() == plan.priceRupees() * 100L) {
            right.add(plan);
            return;
        }
        catalog.markWrong(plan);
        log.error("Razorpay plan for {} isn't monthly at ₹{} (found: {}): {} is not offered; fix its "
                + "RAZORPAY_PLAN_ID_{}", plan, plan.priceRupees(), p, plan, plan);
        throw notOffered();
    }

    /** Every 10 minutes, the plans not checked yet (one server or many: a check only reads). */
    @Scheduled(fixedDelay = 600_000, initialDelay = 60_000)
    public void checkAll() {
        if (!catalog.enabled() || !razorpay.keysSet()) {
            return;
        }
        for (Plan p : Plan.values()) {
            if (catalog.offered(p) && !right.contains(p)) {
                try {
                    require(p);
                } catch (ApiException e) {
                    // Logged above when wrong; Razorpay not answering: next round
                }
            }
        }
    }

    private static ApiException notOffered() {
        return new ApiException(HttpStatus.CONFLICT, "PLAN_NOT_OFFERED", "This plan isn't available yet.");
    }
}

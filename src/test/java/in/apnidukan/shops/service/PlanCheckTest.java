package in.apnidukan.shops.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.shops.domain.Plan;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A plan is sold only once its Razorpay plan is monthly, every month, in rupees, at exactly its price. */
class PlanCheckTest {

    private final RazorpayGateway razorpay = mock(RazorpayGateway.class);

    private PlanCatalog catalog(String start, String grow, String pro) {
        return new PlanCatalog(true, 500, "", start, grow, pro, "", "", "", "", false);
    }

    @Test
    void aRightPlanIsCheckedOnceAndAWrongOneIsNeverOffered() {
        PlanCatalog catalog = catalog("plan_s", "plan_g", "plan_p");
        PlanCheck check = new PlanCheck(razorpay, catalog);
        when(razorpay.keysSet()).thenReturn(true);
        when(razorpay.plan("plan_g")).thenReturn(new RazorpayGateway.RazorpayPlan("monthly", 1, 99_900, "INR"));
        // Pro made at ₹1,799 by mistake
        when(razorpay.plan("plan_p")).thenReturn(new RazorpayGateway.RazorpayPlan("monthly", 1, 179_900, "INR"));
        // Start made yearly
        when(razorpay.plan("plan_s")).thenReturn(new RazorpayGateway.RazorpayPlan("yearly", 1, 49_900, "INR"));

        check.require(Plan.GROW);
        check.require(Plan.GROW);
        verify(razorpay, times(1)).plan("plan_g");
        assertThatThrownBy(() -> check.require(Plan.PRO)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getCode()).isEqualTo("PLAN_NOT_OFFERED"));
        assertThat(catalog.offered(Plan.PRO)).isFalse();
        assertThat(catalog.prices()).doesNotContainKey("PRO");
        check.checkAll();   // the round finds Start wrong too
        assertThat(catalog.offered(Plan.START)).isFalse();
        assertThat(catalog.offered(Plan.GROW)).isTrue();
    }

    @Test
    void twoPlansWithTheSameRazorpayPlanAreNeitherOffered() {
        PlanCatalog catalog = catalog("plan_s", "plan_s", "plan_p");
        assertThat(catalog.offered(Plan.START)).isFalse();
        assertThat(catalog.offered(Plan.GROW)).isFalse();
        assertThat(catalog.offered(Plan.PRO)).isTrue();
    }

    @Test
    void aPlanRazorpayDoesntKnowIsNotOffered() {
        PlanCatalog catalog = catalog("", "plan_g", "");
        when(razorpay.plan("plan_g")).thenThrow(new RazorpayGateway.UnknownToRazorpay("/v1/plans/plan_g"));
        when(razorpay.keysSet()).thenReturn(true);
        assertThatThrownBy(() -> new PlanCheck(razorpay, catalog).require(Plan.GROW)).isInstanceOf(ApiException.class);
        assertThat(catalog.anyOffered()).isFalse();
    }
}

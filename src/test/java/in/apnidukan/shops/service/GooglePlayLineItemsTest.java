package in.apnidukan.shops.service;

import in.apnidukan.shops.domain.Plan;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Google Play purchases read in full: every line item, the deferred change, the replaced purchase. */
class GooglePlayLineItemsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant ASKED = Instant.parse("2026-12-16T06:00:00Z");
    private final PlanCatalog catalog = new PlanCatalog("plan_s", "plan_g", "plan_p", "c_start", "c_grow",
            "c_pro");

    private static String item(String product, String expiry, boolean renews, String deferredTo, String order) {
        return "{\"productId\":\"" + product + "\",\"expiryTime\":\"" + expiry + "\",\"latestSuccessfulOrderId\":\""
                + order + "\",\"autoRenewingPlan\":{\"autoRenewEnabled\":" + renews + ",\"recurringPrice\":"
                + "{\"currencyCode\":\"INR\",\"units\":\"999\"}}"
                + (deferredTo == null ? "" : ",\"deferredItemReplacement\":{\"productId\":\"" + deferredTo + "\"}")
                + "}";
    }

    private static GooglePlay.PlaySubscription read(String items, String linked) {
        return GooglePlay.read(JSON.readTree("{\"subscriptionState\":\"SUBSCRIPTION_STATE_ACTIVE\","
                + "\"acknowledgementState\":\"ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED\","
                + (linked == null ? "" : "\"linkedPurchaseToken\":\"" + linked + "\",")
                + "\"externalAccountIdentifiers\":{\"obfuscatedExternalAccountId\":\"shop-1\"},"
                + "\"lineItems\":[" + items + "]}"));
    }

    private PlaySubscriptions.Plans plans(GooglePlay.PlaySubscription p) {
        // Only PlaySubscriptions.plans is used here: the rest of it needs no Spring
        PlaySubscriptions play = new PlaySubscriptions(null, null, null, null,
                org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class),
                java.time.Clock.systemUTC(), "", false, false, null, catalog, null);
        return play.plans(p, ASKED);
    }

    @Test
    void aDeferredDowngradeWithTwoLineItemsKeepsTheHigherPlanUntilTheRenewal() {
        GooglePlay.PlaySubscription p = read(item("c_grow", "2026-12-29T04:30:00Z", false, null, "GPA.1..0") + ","
                + item("c_start", "2026-12-29T04:30:00Z", true, null, "GPA.1..0"), null);
        assertThat(p.items()).hasSize(2);
        assertThat(p.autoRenewing()).isTrue();   // the second item renews: lineItems[0] alone would say it doesn't
        assertThat(plans(p)).isEqualTo(new PlaySubscriptions.Plans(Plan.GROW, Plan.START, "c_grow"));
    }

    @Test
    void aDeferredReplacementOnOneItemIsTheNextPlan() {
        GooglePlay.PlaySubscription p = read(item("c_pro", "2026-12-29T04:30:00Z", true, "c_grow", "GPA.2..3"),
                null);
        assertThat(p.items().get(0).deferredProductId()).isEqualTo("c_grow");
        assertThat(plans(p)).isEqualTo(new PlaySubscriptions.Plans(Plan.PRO, Plan.GROW, "c_pro"));
    }

    @Test
    void anUpgradeNamesThePurchaseItReplacedAndHasOnlyItsNewPlan() {
        GooglePlay.PlaySubscription p = read(item("c_pro", "2026-12-29T04:30:00Z", true, null, "GPA.3..0"),
                "old-token-ABCDEFGHIJ");
        assertThat(p.linkedPurchaseToken()).isEqualTo("old-token-ABCDEFGHIJ");
        assertThat(p.orderId()).isEqualTo("GPA.3..0");
        assertThat(plans(p)).isEqualTo(new PlaySubscriptions.Plans(Plan.PRO, null, "c_pro"));
        assertThat(p.hasAny(catalog.ourProducts())).isTrue();
        assertThat(read(item("other", "2026-12-29T04:30:00Z", true, null, "GPA.4..0"), null)
                .hasAny(catalog.ourProducts())).isFalse();
    }

    @Test
    void theOrderComesOnlyFromTheLineItemNeverFromTheDeprecatedLatestOrderId() {
        // Tanvi's P11: SubscriptionPurchaseV2.latestOrderId is deprecated; only lineItems' latestSuccessfulOrderId
        GooglePlay.PlaySubscription p = GooglePlay.read(JSON.readTree("{\"subscriptionState\":\"SUBSCRIPTION_STATE_ACTIVE\","
                + "\"latestOrderId\":\"GPA.9..9\","
                + "\"lineItems\":[{\"productId\":\"c_grow\",\"expiryTime\":\"2026-12-29T04:30:00Z\"}]}"));
        assertThat(p.orderId()).isNull();
        assertThat(read(item("c_grow", "2026-12-29T04:30:00Z", true, null, "GPA.6..2"), null).orderId())
                .isEqualTo("GPA.6..2");
    }

    @Test
    void theLatestEndOfAnyItemIsThePurchasesEnd() {
        GooglePlay.PlaySubscription p = read(item("c_start", "2026-12-20T04:30:00Z", false, null, "GPA.5..0") + ","
                + item("c_grow", "2027-01-20T04:30:00Z", true, null, "GPA.5..1"), null);
        assertThat(p.expiresAt()).isEqualTo(Instant.parse("2027-01-20T04:30:00Z"));
        assertThat(p.productId()).isEqualTo("c_grow");
    }
}

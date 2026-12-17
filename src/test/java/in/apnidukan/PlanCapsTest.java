package in.apnidukan;

import in.apnidukan.salon.domain.SalonPlan;
import in.apnidukan.salon.service.SalonFeatures;
import in.apnidukan.shops.domain.Plan;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The WhatsApp caps live in two modules (they share no classes): the plans view shows shops' Plan.whatsAppCap, the
 * sending counts against salon's SalonFeatures.cap. They must say the same, plan by plan.
 */
class PlanCapsTest {

    @Test
    void thePlansViewsCapsAreTheOnesTheSendingCountsAgainst() {
        assertThat(Plan.values()).hasSize(SalonPlan.values().length);
        for (Plan p : Plan.values()) {
            assertThat(p.whatsAppCap()).as(p.name()).isEqualTo(SalonFeatures.cap(SalonPlan.valueOf(p.name())));
        }
        assertThat(Plan.START.whatsAppCap()).isZero();
        assertThat(Plan.GROW.whatsAppCap()).isEqualTo(150);
        assertThat(Plan.PRO.whatsAppCap()).isEqualTo(300);
    }
}

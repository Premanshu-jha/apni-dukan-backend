package in.apnidukan.salon.repo;

import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A customer's Past list (AppointmentStore.PAST_SQL, PAST_AFTER_SQL): their own bookings and the walk-in visits they
 * were asked to rate. Its form must let the planner reach both through their indexes (ix_appointments_customer,
 * ix_walk_in_follow_ups_prompt_to). "customer_id = ? OR id IN (subquery)" could only be read by scanning every
 * appointment (EXPLAIN at 4 million rows: a parallel seq scan, 580 ms; the UNION ALL form 0.2 ms; Sneha's re-check).
 * With sequential scans made a last resort, no plan may read the whole table.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest
class PastQueryIntegrationTest {

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void thePastListNeverScansEveryAppointment() {
        TestData.clean(jdbc);
        UUID customer = UUID.randomUUID();
        TestData.user(jdbc, customer, "9848000001");
        Instant now = Instant.parse("2026-12-17T06:30:00Z");
        jdbc.execute("ANALYZE appointments");
        jdbc.execute("ANALYZE walk_in_follow_ups");
        for (boolean after : List.of(false, true)) {
            String sql = after ? AppointmentStore.PAST_AFTER_SQL : AppointmentStore.PAST_SQL;
            Object[] args = !after
                    ? new Object[] {customer, customer, customer, AppointmentStore.at(now), 21}
                    : new Object[] {customer, customer, customer, AppointmentStore.at(now), AppointmentStore.at(now),
                            AppointmentStore.at(now), UUID.randomUUID(), 21};
            List<String> plan = new TransactionTemplate(transactions).execute(t -> {
                jdbc.execute("SET LOCAL enable_seqscan = off");
                return jdbc.queryForList("EXPLAIN (COSTS OFF) " + sql, String.class, args);
            });
            assertThat(String.join("\n", plan)).as(String.join("\n", plan))
                    .doesNotContain("Seq Scan on appointments")
                    .contains("ix_appointments_customer").contains("ix_walk_in_follow_ups_prompt_to");
        }
    }
}

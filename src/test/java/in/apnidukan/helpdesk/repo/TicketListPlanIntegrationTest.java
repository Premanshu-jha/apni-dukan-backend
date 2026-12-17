package in.apnidukan.helpdesk.repo;

import in.apnidukan.helpdesk.domain.TicketStatus;
import in.apnidukan.support.TestContainers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F3 (Siddharth): the admin ticket list, Pro salons' tickets first, is read in index order. Each status and Pro group
 * is its own branch, cut at the page (LIMIT) on an index scan (V182, V183), and only the branches' few rows are sorted
 * at the top: never a sort of every open ticket (111 ms at 600k tickets). Checked on the plan Postgres picks for a
 * table of {@value #ROWS} tickets (mostly resolved, a tenth from Pro salons) with fresh statistics, written, analysed
 * and explained in one transaction that is rolled back, the statistics then taken again from the real rows.
 *
 * <p>Why not on the shared test table as it is (seen failing once in CI, 17 Dec 2026): it holds a handful of rows
 * left by other test classes, or none, and its statistics are whatever autovacuum last saw. Every index then costs
 * the same (about 8, one row expected), so Postgres was free to read a branch by another index (the unresolved-due
 * one) and sort its "one row": a tie decided by leftover state, not the plan a big table gets.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest
class TicketListPlanIntegrationTest {

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TicketStore store;
    @Autowired PlatformTransactionManager transactions;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final EnumSet<TicketStatus> ACTIVE = EnumSet.of(TicketStatus.OPEN, TicketStatus.WAITING);

    /** Tickets written for the plan (a few seconds; rolled back). */
    static final int ROWS = 30_000;

    @Test
    void everyPageOfTheProFirstListIsIndexOrderedBranchesWithOneSmallSortOnTop() {
        Instant at = Instant.parse("2026-12-17T06:30:00Z");
        UUID someone = UUID.randomUUID();
        List<TicketStore.Query> pages = List.of(
                // The first page: Pro and non-Pro of both statuses
                store.listQuery(null, ACTIVE, false, false, false, null, null, null, false, null, null, null, 50),
                // After a Pro ticket: the rest of the Pro group, then the non-Pro group from its start
                store.listQuery(null, ACTIVE, false, false, false, null, null, null, false, at, UUID.randomUUID(),
                        true, 50),
                // One support person's, after a non-Pro ticket
                store.listQuery(someone, ACTIVE, false, false, false, null, null, null, false, at, UUID.randomUUID(),
                        false, 50),
                // Pro only
                store.listQuery(null, ACTIVE, false, false, true, null, null, null, false, null, null, null, 50));
        List<JsonNode> plans = plans(pages, someone);
        for (int i = 0; i < pages.size(); i++) {
            TicketStore.Query q = pages.get(i);
            JsonNode plan = plans.get(i);
            List<JsonNode> sorts = new ArrayList<>();
            List<JsonNode> appends = new ArrayList<>();
            walk(plan, sorts, appends);
            assertThat(appends).as(q.sql()).hasSize(1);
            assertThat(sorts).as("one sort, of the branches' rows only: " + q.sql()).hasSize(1);
            for (JsonNode branch : appends.get(0).path("Plans")) {
                assertThat(branch.path("Node Type").asString()).as(q.sql()).isEqualTo("Limit");
                assertThat(branch.path("Plans").get(0).path("Node Type").asString()).as(q.sql()).startsWith("Index");
            }
        }
    }

    /**
     * The plans of these statements over {@value #ROWS} tickets with their statistics, shared among five support
     * people ({@code someone} one of them, as a support person with a long history); nothing is left behind.
     */
    private List<JsonNode> plans(List<TicketStore.Query> queries, UUID someone) {
        List<JsonNode> out = new ArrayList<>();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(s -> {
                List<UUID> team = new ArrayList<>(List.of(someone));
                for (int i = 1; i < 5; i++) {
                    team.add(UUID.randomUUID());
                }
                for (int i = 0; i < team.size(); i++) {
                    in.apnidukan.support.TestData.user(jdbc, team.get(i), "93999" + String.format("%05d", i));
                }
                jdbc.update("""
                        INSERT INTO tickets (id, source, status, subject, assignee_id, created_at, updated_at,
                                             last_message_at, resolved_at, pro)
                        SELECT gen_random_uuid(), 'CUSTOMER',
                               CASE WHEN g % 10 = 0 THEN 'OPEN' WHEN g % 10 = 1 THEN 'WAITING' ELSE 'RESOLVED' END,
                               'Plan test', (?::uuid[])[1 + (g / 10) % 5], t, t, t, CASE WHEN g % 10 > 1 THEN t END,
                               g % 10 = 3 OR g % 20 = 0
                        FROM generate_series(1, ?) g,
                             LATERAL (SELECT TIMESTAMPTZ '2026-01-01' + g * INTERVAL '10 minutes' AS t) x""",
                        ps -> {
                            ps.setArray(1, ps.getConnection().createArrayOf("uuid", team.toArray()));
                            ps.setInt(2, ROWS);
                        });
                jdbc.execute("ANALYZE tickets");
                // Kept as in the first version of this test: no sequential or bitmap scan, so only index paths and
                // their order are compared
                jdbc.execute("SET LOCAL enable_seqscan = off");
                jdbc.execute("SET LOCAL enable_bitmapscan = off");
                for (TicketStore.Query q : queries) {
                    String json = jdbc.queryForObject("EXPLAIN (FORMAT JSON) " + q.sql(), String.class,
                            q.args().toArray());
                    out.add(JSON.readTree(json).get(0).path("Plan"));
                }
                s.setRollbackOnly();   // the rows go; pg_class's row count is put right below
            });
        } finally {
            jdbc.execute("ANALYZE tickets");
        }
        return out;
    }

    private static void walk(JsonNode node, List<JsonNode> sorts, List<JsonNode> appends) {
        String type = node.path("Node Type").asString("");
        if (type.endsWith("Sort")) {
            sorts.add(node);
        }
        if (type.equals("Append") || type.equals("Merge Append")) {
            appends.add(node);
        }
        for (JsonNode child : node.path("Plans")) {
            walk(child, sorts, appends);
        }
    }
}

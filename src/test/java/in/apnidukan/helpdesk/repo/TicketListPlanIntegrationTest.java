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
 * at the top: never a sort of every open ticket (111 ms at 600k tickets). Checked on the plan Postgres picks, with
 * sequential scans off so the empty test table plans as a big one would.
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
        for (TicketStore.Query q : pages) {
            JsonNode plan = plan(q);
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

    private JsonNode plan(TicketStore.Query q) {
        String json = new TransactionTemplate(transactions).execute(s -> {
            jdbc.execute("SET LOCAL enable_seqscan = off");
            jdbc.execute("SET LOCAL enable_bitmapscan = off");
            return jdbc.queryForObject("EXPLAIN (FORMAT JSON) " + q.sql(), String.class, q.args().toArray());
        });
        return JSON.readTree(json).get(0).path("Plan");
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

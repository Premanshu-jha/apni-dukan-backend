package in.apnidukan.shops.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Every night, compares each salon's row in salon_list with what it must be (salon_list_compare, V299) and makes a wrong one
 * anew. The triggers keep them right, so anything found is a fault to look into: an ERROR with the salons' ids. One server at a
 * time; a batch at a time, reading without a lock. Then the words no salon uses any more leave salon_list_words, where slips of the pen
 * are looked up: nothing else removes them.
 */
@Component
public class CityListCheckJob {

    private static final Logger log = LoggerFactory.getLogger(CityListCheckJob.class);

    private static final Duration MAX_ROUND = Duration.ofMinutes(30);
    /** A round starts no new batch after this long, inside its lease. */
    private static final Duration WORK_FOR = Duration.ofMinutes(28);
    static final int BATCH = 200;
    private static final int NAMED = 20;

    private final JdbcTemplate jdbc;
    private final JobLeases leases;
    private final LongStatements statements;
    private final boolean enabled;

    public CityListCheckJob(JdbcTemplate jdbc, JobLeases leases, LongStatements statements, @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.leases = leases;
        this.statements = statements;
        this.enabled = enabled;
    }

    @Scheduled(cron = "0 20 3 * * *", zone = "Asia/Kolkata")
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("city-list-check", MAX_ROUND, () -> {
                runOnce();
                forgetWords();
            });
        }
    }

    private record Compared(UUID shopId, boolean wrong) {
    }

    /** One round over every salon; how many rows were wrong. Tests call it. */
    public int runOnce() {
        long stopAt = System.nanoTime() + WORK_FOR.toNanos();
        UUID after = new UUID(0, 0);
        List<UUID> repaired = new java.util.ArrayList<>();
        List<Compared> batch;
        do {
            batch = jdbc.query("SELECT shop_id, wrong FROM salon_list_compare(?, ?)", (rs, i) ->
                    new Compared(rs.getObject(1, UUID.class), rs.getBoolean(2)), after, BATCH);
            for (Compared c : batch) {
                after = c.shopId();
                if (c.wrong() && repair(c.shopId())) {
                    repaired.add(c.shopId());
                }
            }
            if (batch.size() == BATCH && System.nanoTime() - stopAt >= 0) {
                log.warn("The city list's compare stopped at {}: too many salons for one night", after);
                break;
            }
        } while (batch.size() == BATCH);
        if (!repaired.isEmpty()) {
            log.error("The city list was wrong for {} salons, put right now. Find out why: {}", repaired.size(),
                    repaired.subList(0, Math.min(NAMED, repaired.size())));
        }
        return repaired.size();
    }

    private static final String USED = "SELECT DISTINCT u.word FROM salon_list l, regexp_split_to_table(l.words, '[[:space:][:punct:]]+') AS "
            + "u(word) WHERE char_length(u.word) >= 3";

    /**
     * How many words went; tests call it. A salon named with such a word at this very moment saw it there and wrote none, so what is missing
     * afterwards is added again: the word is gone for a moment at most, and then only its near spellings aren't found.
     */
    public int forgetWords() {
        int gone = statements.run(() -> jdbc.update("DELETE FROM salon_list_words w WHERE NOT EXISTS (SELECT 1 FROM (" + USED
                + ") used WHERE used.word = w.word)"));
        if (gone > 0) {
            statements.run(() -> jdbc.update("INSERT INTO salon_list_words (word) SELECT used.word FROM (" + USED + ") used WHERE NOT EXISTS ("
                    + "SELECT 1 FROM salon_list_words had WHERE had.word = used.word)"));
            log.info("City list: {} words no salon uses any more deleted", gone);
        }
        return gone;
    }

    private boolean repair(UUID shopId) {
        try {
            jdbc.query("SELECT salon_list_refresh(?)", rs -> { }, shopId);
            return true;
        } catch (DataAccessException e) {
            log.error("The city list is wrong for salon {} and couldn't be put right: {}", shopId, e.getClass().getSimpleName());
            return false;
        }
    }
}

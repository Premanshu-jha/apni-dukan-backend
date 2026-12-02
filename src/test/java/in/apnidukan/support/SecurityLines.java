package in.apnidukan.support;

import org.springframework.jdbc.core.JdbcTemplate;

/** Reads the security log in tests. */
public final class SecurityLines {

    private SecurityLines() {
    }

    /**
     * The count {@code countSql} gives, waiting up to 5 s for it to reach {@code expected}: a change on the admin
     * website is logged just after its answer went out, so a test can read before the line is there.
     */
    public static int await(JdbcTemplate jdbc, String countSql, int expected) {
        long until = System.nanoTime() + 5_000_000_000L;
        int n;
        do {
            Integer found = jdbc.queryForObject(countSql, Integer.class);
            n = found == null ? 0 : found;
            if (n >= expected) {
                return n;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return n;
            }
        } while (System.nanoTime() < until);
        return n;
    }
}

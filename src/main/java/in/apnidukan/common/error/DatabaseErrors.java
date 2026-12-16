package in.apnidukan.common.error;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;

/** Helpers for telling apart the database's refusals, e.g. which unique key was hit. */
public final class DatabaseErrors {

    private DatabaseErrors() {
    }

    /**
     * Whether the database refused the write because of this named constraint (a unique key, an exclusion rule,
     * a check). The constraint's name is set in the Flyway migration. Walks the causes, because Spring wraps
     * Hibernate's exception, which wraps the driver's.
     */
    public static boolean violated(DataIntegrityViolationException e, String constraint) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.hibernate.exception.ConstraintViolationException c
                    && constraint.equalsIgnoreCase(c.getConstraintName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the database refused the write with this SQL state, e.g. 23P01 (an exclusion rule such as "no two
     * appointments of one barber overlap"). For writes made with plain SQL (JdbcTemplate), where no constraint
     * name is passed up.
     */
    public static boolean hasSqlState(DataAccessException e, String sqlState) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql && sqlState.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a plain-SQL write (JdbcTemplate) was refused by this named unique key (SQL state 23505). Postgres
     * names the key in its message ("... violates unique constraint "name""); the name is set by the migration.
     */
    public static boolean violatedUnique(DataAccessException e, String constraint) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql && "23505".equals(sql.getSQLState())
                    && sql.getMessage() != null && sql.getMessage().contains("\"" + constraint + "\"")) {
                return true;
            }
        }
        return false;
    }

    /**
     * What a refused write may say in a log line: the SQL state and the first line of the database's own message
     * ("new row for relation "x" violates check constraint "y""), never its Detail ("Failing row contains (...)",
     * "Key (phone)=(...)"), which repeats the values written, phone numbers included.
     */
    public static String withoutRowData(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql) {
                String m = sql.getMessage() == null ? "" : sql.getMessage();
                int cut = m.indexOf('\n');
                int detail = m.indexOf("Detail:");
                int end = cut < 0 ? m.length() : cut;
                if (detail >= 0 && detail < end) {
                    end = detail;
                }
                return "SQL state " + sql.getSQLState() + ": " + m.substring(0, end).strip();
            }
        }
        return e.getClass().getSimpleName();
    }
}

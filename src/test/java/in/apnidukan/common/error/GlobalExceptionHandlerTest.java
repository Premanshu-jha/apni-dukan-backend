package in.apnidukan.common.error;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void aDataStoreThatDoesntAnswerIs503WithRetryAfter() {
        for (Exception e : new Exception[] {new RedisConnectionFailureException("down"), new QueryTimeoutException("slow"),
                new org.springframework.data.redis.RedisSystemException("x", new io.lettuce.core.RedisException("Commands are rejected")),
                new org.springframework.transaction.CannotCreateTransactionException("no connection")}) {
            ResponseEntity<ErrorResponse> r = handler.handleUnavailable(e);
            assertThat(r.getStatusCode().value()).isEqualTo(503);
            assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("5");
            assertThat(r.getBody().code()).isEqualTo("SERVICE_BUSY");
        }
    }

    @Test
    void aRefusedWriteIs500AndItsLogLineNeverRepeatsTheRowsValues() {
        java.sql.SQLException pg = new java.sql.SQLException("ERROR: new row for relation \"walk_in_contacts\" violates "
                + "check constraint \"walk_in_contacts_phone_check\"\n  Detail: Failing row contains (a1, s1, 1234567890, f).",
                "23514");
        org.springframework.dao.DataIntegrityViolationException e =
                new org.springframework.dao.DataIntegrityViolationException("PreparedStatementCallback; SQL [INSERT ...]", pg);
        String line = DatabaseErrors.withoutRowData(e);
        assertThat(line).isEqualTo("SQL state 23514: ERROR: new row for relation \"walk_in_contacts\" violates check "
                + "constraint \"walk_in_contacts_phone_check\"");
        assertThat(line).doesNotContain("1234567890").doesNotContain("Failing row");
        ResponseEntity<ErrorResponse> r = handler.handleRefusedWrite(e);
        assertThat(r.getStatusCode().value()).isEqualTo(500);
        assertThat(r.getBody().code()).isEqualTo("INTERNAL_ERROR");
        // One line with the detail on it (no line break)
        assertThat(DatabaseErrors.withoutRowData(new java.sql.SQLException("ERROR: x Detail: Key (phone)=(9848012345)",
                "23505"))).doesNotContain("9848012345");
    }
}

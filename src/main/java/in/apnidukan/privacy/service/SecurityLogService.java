package in.apnidukan.privacy.service;

import in.apnidukan.common.privacy.SecurityLog;
import in.apnidukan.common.web.ClientAddress;
import in.apnidukan.privacy.repo.SecurityEventStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;

/**
 * The security log (see {@link SecurityLog}): one row in security_events, written with the caller's transaction when
 * there is one (JdbcTemplate joins it), with the network address (ClientAddress, as sign-in limits read it) and the
 * app (X-Clozest-Client) of the request being served. One short insert, no lock taken on anyone's row.
 */
@Service
public class SecurityLogService implements SecurityLog {

    static final String CLIENT_HEADER = "X-Clozest-Client";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(SecurityLogService.class);

    private final SecurityEventStore store;
    private final ClientAddress addresses;
    private final Clock clock;

    public SecurityLogService(SecurityEventStore store, ClientAddress addresses, Clock clock) {
        this.store = store;
        this.addresses = addresses;
        this.clock = clock;
    }

    @Override
    public void record(Kind kind, UUID userId, Map<String, ?> detail) {
        HttpServletRequest request = currentRequest();
        String ip = request == null ? null : clip(addresses.of(request), 64);
        String client = request == null ? null : clip(request.getHeader(CLIENT_HEADER), 20);
        String json = detail == null || detail.isEmpty() ? null : JSON.writeValueAsString(detail);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // Kept exactly when what it describes commits (and a failure rolls that back too)
            store.insert(clock.instant(), userId, kind.name(), ip, client, json);
            return;
        }
        try {
            store.insert(clock.instant(), userId, kind.name(), ip, client, json);
        } catch (DataAccessException e) {
            // On its own (a code already sent by SMS): the person's request still succeeds; the gap is logged loudly
            log.error("Security log line {} not written: {}", kind, e.getClass().getSimpleName());
        }
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        String v = value.strip();
        return v.isEmpty() ? null : v.length() <= max ? v : v.substring(0, max);
    }
}

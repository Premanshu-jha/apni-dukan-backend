package in.apnidukan.salon.service;

import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.repo.WalkInWhatsAppStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Our team's one stop for WhatsApp (api.md part 3, "One stop for our team"): super admins only, every pause and resume
 * logged (whatsapp_pauses: who, why, when). While paused nothing goes on WhatsApp, on every server (each claim reads it);
 * what waits keeps its date and is dropped by its own rule (a thank-you 3 days after it was queued). In-app messages go on.
 */
@Service
public class WhatsAppPauses {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppPauses.class);
    /** The longest reason kept. */
    static final int REASON_MAX = 200;

    private final WalkInWhatsAppStore store;
    private final UserDirectory users;
    private final Clock clock;

    public WhatsAppPauses(WalkInWhatsAppStore store, UserDirectory users, Clock clock) {
        this.store = store;
        this.users = users;
        this.clock = clock;
    }

    /** Where it stands. @param since the newest pause or resume (null: never) */
    public record State(boolean paused, String reason, Instant since) {
    }

    @Transactional
    public State pause(UUID by, String reason) {
        requireSuperAdmin(by);
        String why = reason == null ? "" : reason.strip();
        if (why.isEmpty() || why.length() > REASON_MAX) {
            throw ApiException.badRequest("VALIDATION_FAILED", "Say why WhatsApp is paused (at most " + REASON_MAX
                    + " characters).");
        }
        Instant now = clock.instant();
        store.pauseLog(true, why, by, now);
        log.warn("WhatsApp to walk-ins paused by a super admin");
        return new State(true, why, now);
    }

    @Transactional
    public State resume(UUID by) {
        requireSuperAdmin(by);
        Instant now = clock.instant();
        store.pauseLog(false, null, by, now);
        log.warn("WhatsApp to walk-ins resumed by a super admin");
        return new State(false, null, now);
    }

    /**
     * A held salon's thank-yous go again (the safety brake), now: super admins only, logged. Returns how many held
     * thank-yous were let go (0 when none were waiting, even if a hold ended), not how many holds.
     */
    @Transactional
    public int release(UUID by, UUID shopId) {
        requireSuperAdmin(by);
        Instant now = clock.instant();
        int holds = store.releaseHolds(shopId, by, now);
        int thankYous = holds == 0 ? 0 : store.sendHeldNow(shopId, now);
        log.warn("A salon's held WhatsApp thank-yous were released by a super admin ({} holds, {} thank-yous)", holds,
                thankYous);
        return thankYous;
    }

    /** The salons held now (super admins). */
    @Transactional(readOnly = true)
    public java.util.List<Held> holds(UUID by) {
        requireSuperAdmin(by);
        return store.openHolds().stream().map(h -> new Held(h.shopId(), h.day(), h.yeses(), h.heldAt())).toList();
    }

    /** A salon held by the safety brake: its India day, its new yeses that day, since when. */
    public record Held(UUID shopId, java.time.LocalDate day, int yeses, Instant heldAt) {
    }

    @Transactional(readOnly = true)
    public State state() {
        return store.lastPause().map(p -> new State(p.paused(), p.reason(), p.at()))
                .orElse(new State(false, null, null));
    }

    private void requireSuperAdmin(UUID userId) {
        if (users.teamRole(userId) != TeamRole.SUPER_ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPER_ADMIN_ONLY", "Only a super admin can do this.");
        }
    }
}

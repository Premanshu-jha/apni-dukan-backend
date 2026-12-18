package in.apnidukan.common.security;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * When a device's sign-in began (the auth module's refresh tokens: the oldest kept of that sign-in). Nikhil's F1b/F1c:
 * devices registered before the sign-in doing something are the account's own, not that sign-in's.
 */
public interface SignInStarts {

    /** Empty when it can't be found (no session id, or its tokens are gone). */
    Optional<Instant> started(UUID userId, UUID sessionId);
}

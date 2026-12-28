package in.apnidukan.salon.service;

import in.apnidukan.common.context.PhoneChangeListener;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.privacy.PrivacyVault;
import in.apnidukan.salon.repo.PausedNumberStore;
import in.apnidukan.salon.repo.StrikeStore;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Until when a customer's online booking is paused: by the account's own strikes, or because its number is ({@link #keepOnNumber}). An
 * account may be deleted while it is paused; the pause then stays on the number until it ends, so that signing up again with it is no way round,
 * and one whose account moves to another number leaves it on the old one. The number is kept only as a keyed hash.
 */
@Component
public class BookingPauses implements PhoneChangeListener {

    private static final String PURPOSE = "booking-pause";

    private final StrikeStore strikes;
    private final PausedNumberStore numbers;
    private final UserDirectory users;
    private final PrivacyVault vault;
    private final Clock clock;

    BookingPauses(StrikeStore strikes, PausedNumberStore numbers, UserDirectory users, PrivacyVault vault, Clock clock) {
        this.strikes = strikes;
        this.numbers = numbers;
        this.users = users;
        this.vault = vault;
        this.clock = clock;
    }

    Optional<Instant> until(UUID customerId, Instant now) {
        Person p = users.find(List.of(customerId)).get(customerId);
        return Stream.concat(ofAccount(customerId, now).stream(), ofNumber(p == null ? null : p.phone(), now).stream()).max(Instant::compareTo);
    }

    private Optional<Instant> ofAccount(UUID customerId, Instant now) {
        return BookingService.blockedUntil(strikes.since(customerId, now.minus(BookingService.STRIKE_WINDOW)
                .minus(BookingService.BLOCK_FOR)), now);
    }

    /** Only what stays on the number of an account that was deleted or moved. */
    Optional<Instant> ofNumber(String phone, Instant now) {
        return phone == null ? Optional.empty() : numbers.until(vault.mark(PURPOSE, phone), now);
    }

    /** The account is about to be deleted, in the caller's transaction, its number still there. Nothing for one that isn't paused. */
    void keepOnNumber(UUID customerId, Instant now) {
        Person p = users.find(List.of(customerId)).get(customerId);
        if (p != null && p.phone() != null) {
            ofAccount(customerId, now).ifPresent(until -> numbers.pause(vault.mark(PURPOSE, p.phone()), until));
        }
    }

    @Override
    public void phoneChanged(UUID userId, String oldPhone, String newPhone) {
        Instant now = clock.instant();
        // The account takes its own strikes along, and support may still take one back; what the number had goes to the new one too
        ofNumber(oldPhone, now).ifPresent(until -> numbers.pause(vault.mark(PURPOSE, newPhone), until));
        if (oldPhone != null) {
            ofAccount(userId, now).ifPresent(until -> numbers.pause(vault.mark(PURPOSE, oldPhone), until));
        }
    }

    @Override
    public void phoneRecovered(UUID userId, String oldPhone, String newPhone) {
        phoneChanged(userId, oldPhone, newPhone);
    }
}

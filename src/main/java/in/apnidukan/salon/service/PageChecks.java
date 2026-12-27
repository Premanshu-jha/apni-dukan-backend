package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.PageCheck;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.CardCheckStore;
import in.apnidukan.salon.repo.PageCheckStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

/**
 * Starts the check of what an owner wrote or photographed for his salon's page: the same check, the same money a day and the same
 * stop after too many refusals as for his own cards (CardChecks), with limits of its own, since a page takes up to 12 photos. The
 * caller holds the salon (its calendar lock) and its owner, so limits hold when requests come together. PageCheckJob asks the AI,
 * PageVerdicts writes what came of it.
 */
@Service
class PageChecks {

    static final int A_DAY = 30;
    static final int IN_30_DAYS = 120;
    static final Duration MONTH = CardChecks.MONTH;

    private final PageCheckStore checks;
    private final CardCheckStore cards;
    private final CardCheckSettings settings;
    private final ShopDirectory shops;

    PageChecks(PageCheckStore checks, CardCheckStore cards, CardCheckSettings settings, ShopDirectory shops) {
        this.checks = checks;
        this.cards = cards;
        this.settings = settings;
        this.shops = shops;
    }

    /**
     * 409 CARD_CHECK_OFF, CARD_OWN_STOPPED; 429 CARD_CHECKS_LIMIT (details per: DAY or MONTH). The codes of own cards: the app has the
     * words.
     *
     * @param more how many checks are about to start
     */
    void requireAllowed(UUID shopId, UUID ownerId, int more, Instant now) {
        if (!settings.on()) {
            throw new ApiException(HttpStatus.CONFLICT, "CARD_CHECK_OFF",
                    "Your own photos and words can't be added right now. Try again later.");
        }
        if (cards.anyLocked(shopId, ownerId) || cards.strikesSince(shopId, ownerId, now.minus(MONTH)) >= CardChecks.STOP_AT) {
            throw new ApiException(HttpStatus.CONFLICT, "CARD_OWN_STOPPED",
                    "Some of your photos or words couldn't be used, so our team has to look first. Please write to us.");
        }
        Instant midnight = LocalDate.ofInstant(now, SalonTime.ZONE).atStartOfDay(SalonTime.ZONE).toInstant();
        if (checks.startedSince(shopId, ownerId, midnight) + more > A_DAY) {
            throw limit("DAY", "You added many photos and words today. Try again tomorrow.");
        }
        if (checks.startedSince(shopId, ownerId, now.minus(MONTH)) + more > IN_30_DAYS) {
            throw limit("MONTH", "You added many photos and words this month. Try again later.");
        }
    }

    private static ApiException limit(String per, String message) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "CARD_CHECKS_LIMIT", message, Map.of("per", per));
    }

    /** 409 CARD_REFUSED: the very same words were refused in the last 30 days. */
    void requireNotRefused(UUID shopId, String words, Instant now) {
        checks.wordsRefused(shopId, CardChecks.print(words), now.minus(MONTH)).ifPresent(c -> {
            throw new ApiException(HttpStatus.CONFLICT, "CARD_REFUSED", "We checked these words already and can't use them. Write "
                    + "others.", Map.of("part", "WORDS", "reason", c.reason().name()));
        });
    }

    /**
     * Before the salon's first approval it only waits: nobody could see it yet, and made-up salons don't use up the day's money.
     *
     * @param photo null: his own words, then {@code words} says which
     * @param known why it can't be used, when that is plain without looking; he can still ask our team
     */
    UUID start(UUID shopId, UUID ownerId, UUID photo, String words, CardRefusal known, Instant now) {
        PageCheck check = new PageCheck(UUID.randomUUID(), shopId, ownerId, photo, known == null ? CardCheck.State.WAITING
                : CardCheck.State.REFUSED, null, known, now, null, null, null, known == null ? null : now);
        checks.add(check, CardChecks.print(words), shops.needsEditCode(shopId) ? now : null);
        return check.id();
    }
}

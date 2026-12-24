package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.api.SalonOwnCardViews.OwnAllowed;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.CardCheckStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.SalonOwnCardStore.Next;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * An owner's own picture and own words, from "Use this" until somebody decided: what has to be checked, how often a salon
 * may, and the card waiting beside the one he has (SalonOwnCards calls it, inside its transaction and holding the salon's
 * and the owner's rows). CardCheckJob asks the AI, CardVerdicts writes what came of it.
 *
 * <p>One verdict for a picture, and one for words, in the whole salon: refused on one card, they are refused on the other,
 * whichever answer came first. Limits, refusals and locks are the salon's and the person's: a new salon starts nothing anew.
 */
@Service
class CardChecks {

    static final int A_DAY = 10;
    static final int IN_30_DAYS = 40;
    /** This many refusals and take-offs in {@link #MONTH} stop own pictures and words until our team allows them again. */
    static final int STOP_AT = 5;
    static final Duration MONTH = Duration.ofDays(30);

    private final CardCheckStore checks;
    private final SalonOwnCardStore cards;
    private final CardCheckSettings settings;
    private final FileRefs files;
    private final ShopDirectory shops;

    CardChecks(CardCheckStore checks, SalonOwnCardStore cards, CardCheckSettings settings, FileRefs files,
               ShopDirectory shops) {
        this.checks = checks;
        this.cards = cards;
        this.settings = settings;
        this.files = files;
        this.shops = shops;
    }

    /**
     * @param picture null: there is none, or it was found fine before
     * @param words   the same
     */
    record Unchecked(UUID picture, String words) {
        boolean any() {
            return picture != null || words != null;
        }
    }

    /**
     * What of this card nobody has looked at yet. Words he didn't change aren't checked again. 409 CARD_REFUSED for what was
     * refused, asked first: a yes on another card never comes before a no.
     */
    Unchecked unchecked(UUID shopId, UUID ownerId, CardContent c, Instant now) {
        refused(shopId, c, now).ifPresent(r -> {
            throw new ApiException(HttpStatus.CONFLICT, "CARD_REFUSED", "This was checked already and can't be used. Choose "
                    + "another picture, or write other words.", Map.of("part", r.part().name(), "reason", r.reason().name()));
        });
        return open(shopId, ownerId, c);
    }

    /** As long as he is shown it (SalonCardCleanupJob); also while our team looks at it again. */
    Optional<CardCheck> refused(UUID shopId, CardContent c, Instant now) {
        UUID picture = c.own() ? c.photoFileId() : null;
        String print = print(c.words());
        return picture == null && print == null ? Optional.empty() : checks.refusedBefore(shopId, picture, print,
                now.minus(MONTH));
    }

    Unchecked open(UUID shopId, UUID ownerId, CardContent c) {
        UUID picture = c.own() && (!cards.fine(shopId, ownerId, c.photoFileId(), null)
                || cards.spareWhileHidden(shopId, ownerId, c.photoFileId())) ? c.photoFileId() : null;
        String words = c.words() != null && !cards.fine(shopId, ownerId, null, c.words()) ? c.words() : null;
        return new Unchecked(picture, words);
    }

    OwnAllowed allowed(UUID shopId, UUID ownerId, Instant now) {
        if (!settings.on()) {
            return OwnAllowed.OFF;
        }
        if (checks.anyLocked(shopId, ownerId) || checks.strikesSince(shopId, ownerId, now.minus(MONTH)) >= STOP_AT) {
            return OwnAllowed.STOPPED;
        }
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        if (checks.startedSince(shopId, ownerId, today.atStartOfDay(SalonTime.ZONE).toInstant()) >= A_DAY) {
            return OwnAllowed.DAY_LIMIT;
        }
        return checks.startedSince(shopId, ownerId, now.minus(MONTH)) >= IN_30_DAYS ? OwnAllowed.MONTH_LIMIT
                : OwnAllowed.YES;
    }

    /**
     * This is the next card, once it is checked; the one he has now goes on. The same again while it is being checked (a
     * double tap) starts nothing new. Before the salon's first approval it only waits: nobody could see it yet, and made-up
     * salons don't use up the day's money.
     */
    void start(UUID shopId, UUID ownerId, CardKind kind, CardContent content, Unchecked what, boolean on, Instant now) {
        Optional<Next> before = cards.next(shopId, kind);
        if (before.filter(n -> n.card().check() == SalonCard.Check.CHECKING && n.card().content().equals(content))
                .isPresent()) {
            cards.nextGoesOn(before.get().card().id(), on);
            return;
        }
        requireAllowed(allowed(shopId, ownerId, now));
        drop(shopId, kind, now);
        SalonCard card = new SalonCard(UUID.randomUUID(), shopId, kind, ownerId, content, SalonCard.Check.CHECKING, false,
                null, now, null, null);
        cards.addNext(card, on);
        checks.add(new CardCheck(UUID.randomUUID(), card.id(), shopId, ownerId, kind, what.picture(), what.words() != null,
                CardCheck.State.WAITING, null, null, null, false, now, approvedOnce(shopId) ? now : null, null, null, null,
                false), print(what.words()));
    }

    private boolean approvedOnce(UUID shopId) {
        return shops.needsEditCode(shopId);
    }

    CardCheck of(SalonCard next) {
        return checks.ofCard(next.id()).orElseThrow();
    }

    /** Only the card he has now is left; an answer still to come changes nothing. */
    void drop(UUID shopId, CardKind kind, Instant now) {
        cards.dropNext(shopId, kind, now).ifPresent(checks::drop);
    }

    /** "Is this a mistake?". Again while our team looks: nothing changes. 409 NOTHING_REFUSED. */
    void ask(UUID shopId, CardKind kind, Instant now) {
        Next next = cards.next(shopId, kind).orElseThrow(CardChecks::nothingRefused);
        CardCheck check = checks.ofCard(next.card().id()).orElseThrow(CardChecks::nothingRefused);
        if (check.state() == CardCheck.State.PERSON) {
            return;
        }
        if (!checks.ask(check.id(), now)) {
            throw nothingRefused();
        }
        cards.nextIs(next.card().id(), SalonCard.Check.CHECKING);
    }

    /** The picture's file stays while a card has it: held, so the clean-up can't take it now. 400 CARD_PICTURE_GONE. */
    void keepPicture(UUID shopId, UUID ownerId, UUID picture) {
        if (picture == null) {
            throw SalonCalendar.invalid("photoFileId", "send the picture first");
        }
        if (!cards.isPictureOf(picture, shopId, ownerId) || !files.tryKeep(picture)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CARD_PICTURE_GONE",
                    "This picture isn't here any more. Send it again.");
        }
    }

    private static void requireAllowed(OwnAllowed allowed) {
        switch (allowed) {
            case YES -> {
            }
            case OFF -> throw new ApiException(HttpStatus.CONFLICT, "CARD_CHECK_OFF",
                    "Your own pictures and words can't be added right now. Choose a ready card and line.");
            case STOPPED -> throw new ApiException(HttpStatus.CONFLICT, "CARD_OWN_STOPPED",
                    "Some of your pictures or words couldn't be used, so our team has to look first. Please write to us.");
            case DAY_LIMIT -> throw limit("DAY", "You added many pictures and words today. Try again tomorrow.");
            case MONTH_LIMIT -> throw limit("MONTH", "You added many pictures and words this month. Try again later.");
        }
    }

    private static ApiException limit(String per, String message) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "CARD_CHECKS_LIMIT", message, Map.of("per", per));
    }

    private static ApiException nothingRefused() {
        return new ApiException(HttpStatus.CONFLICT, "NOTHING_REFUSED", "There is nothing to ask our team about.");
    }

    /** null for none. */
    static String print(String words) {
        if (words == null) {
            return null;
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(words.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available in Java", e);
        }
    }
}

package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardCheck.By;
import in.apnidukan.salon.domain.CardCheck.WhyLocked;
import in.apnidukan.salon.domain.CardCheck.WhyPerson;
import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardOffReason;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.repo.CardCheckStore;
import in.apnidukan.salon.repo.CardCheckStore.Taken;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.SalonOwnCardStore.Next;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Writes what came of a check, the AI's and our team's, in one short transaction each. The salon's and the owner's rows are
 * held first, as in a save, so a verdict and "Use this", "Don't use this photo", a closing or a hand-over are one after the
 * other: a verdict on a card that isn't the next one any more writes nothing, and of two verdicts on one check the first
 * one stays. The owner is told in the same transaction, in his language.
 *
 * <p>A verdict is the picture's, or the words', not the card's. A no ends every other card of the salon with the same, also
 * one that passed a moment before; a yes of the AI never comes over a no; only our team's yes overturns one.
 */
@Service
class CardVerdicts {

    static final String TYPE = "SALON_CARD_";

    private final ShopMemberships memberships;
    private final CardCheckStore checks;
    private final SalonOwnCardStore cards;
    private final CardSendStore sends;
    private final CardChecks open;
    private final SalonOwnCards own;
    private final FileRefs files;
    private final Notifications notifications;
    private final Clock clock;

    CardVerdicts(ShopMemberships memberships, CardCheckStore checks, SalonOwnCardStore cards, CardSendStore sends,
                 CardChecks open, SalonOwnCards own, FileRefs files, Notifications notifications, Clock clock) {
        this.memberships = memberships;
        this.checks = checks;
        this.cards = cards;
        this.sends = sends;
        this.open = open;
        this.own = own;
        this.files = files;
        this.notifications = notifications;
        this.clock = clock;
    }

    /**
     * What of a check still has to be asked, just before asking: the other card with the same picture may have its answer
     * already. Empty: nothing, it is settled.
     */
    @Transactional
    public Optional<CardChecks.Unchecked> toAsk(Taken t) {
        Optional<Next> next = hold(t.check());
        if (next.isEmpty()) {
            return Optional.empty();
        }
        SalonCard card = next.get().card();
        if (refusedBefore(next.get(), t)) {
            return Optional.empty();
        }
        CardChecks.Unchecked left = open.open(card.shopId(), card.ownerId(), card.content());
        if (!left.any()) {
            passed(t, By.CODE, false);
            return Optional.empty();
        }
        return Optional.of(left);
    }

    /** Refused as the same thing was on another card. */
    private boolean refusedBefore(Next next, Taken t) {
        Optional<CardCheck> before = open.refused(next.card().shopId(), next.card().content());
        before.ifPresent(r -> refuse(next, r.part(), r.reason(),
                () -> checks.refused(t, By.CODE, r.part(), r.reason(), now())));
        return before.isPresent();
    }

    /** The AI found nothing wrong. False: too late. */
    @Transactional
    public boolean passed(Taken t, By by, boolean madeWithAi) {
        Optional<Next> next = hold(t.check());
        if (next.isEmpty()) {
            return false;
        }
        Next n = next.get();
        Optional<SalonCard> off = takenOffLike(n);
        if (off.isPresent()) {   // our team took the same thing off meanwhile
            CardPart part = partOf(off.get(), n);
            return refuse(n, part, CardRefusal.OTHER, () -> checks.refused(t, By.CODE, part, CardRefusal.OTHER, now()));
        }
        if (refusedBefore(n, t)) {
            return false;
        }
        SalonCard c = n.card();
        if (by != By.CODE && checks.takenOffSince(c.shopId(), c.ownerId(), now().minus(CardChecks.MONTH)) > 0) {
            // It passed the AI last time too: one cut pixel makes it another file
            return checks.toPerson(t, WhyPerson.TAKEN_OFF, now());
        }
        boolean ai = madeWithAi || c.content().own() && cards.foundMadeWithAi(c.shopId(), c.content().photoFileId());
        return pass(n, ai, () -> checks.passed(t, by, ai, now()));
    }

    @Transactional
    public boolean refused(Taken t, By by, CardPart part, CardRefusal reason) {
        return hold(t.check()).filter(n -> refuse(n, part, reason, () -> checks.refused(t, by, part, reason, now())))
                .isPresent();
    }

    /**
     * Refused like any other for the owner, and the picture is locked away. Also when he put it away meanwhile: what was
     * seen on it doesn't change by that. True: locked now.
     */
    @Transactional
    public boolean locked(Taken t, By by, CardRefusal reason, WhyLocked why) {
        CardCheck c = t.check();
        hold(c).ifPresent(n -> refuse(n, CardPart.PICTURE, reason,
                () -> checks.refused(t, by, CardPart.PICTURE, reason, now())));
        return lock(c.picture(), c.shopId(), c.ownerId(), why, null);
    }

    /** Our team says yes. False: decided already, or he chose something else. */
    @Transactional
    public boolean teamPassed(CardCheck check, UUID by, boolean madeWithAi) {
        return hold(check).filter(n -> {
            CardContent c = n.card().content();
            cards.undoEnd(check.shopId(), check.picture(), check.words() ? c.words() : null);
            Optional<SalonCard> off = takenOffLike(n);
            if (off.isPresent()) {   // but the same thing was taken off: that is undone first (put-back)
                CardPart part = partOf(off.get(), n);
                return refuse(n, part, CardRefusal.OTHER,
                        () -> checks.teamRefused(check.id(), by, part, CardRefusal.OTHER, now()));
            }
            boolean ai = madeWithAi && c.photoFileId() != null;
            return pass(n, ai, () -> {
                checks.overturn(check, check.words() ? CardChecks.print(c.words()) : null);
                return checks.teamPassed(check.id(), by, ai, now());
            });
        }).isPresent();
    }

    @Transactional
    public boolean teamRefused(CardCheck check, UUID by, CardPart part, CardRefusal reason) {
        return hold(check).filter(n -> refuse(n, part, reason,
                () -> checks.teamRefused(check.id(), by, part, reason, now()))).isPresent();
    }

    /** Our team saw what nobody may see. False: decided already. */
    @Transactional
    public boolean teamLocked(CardCheck check, UUID by) {
        return teamRefused(check, by, CardPart.PICTURE, CardRefusal.OTHER)
                && lock(check.picture(), check.shopId(), check.ownerId(), WhyLocked.TEAM, by);
    }

    /**
     * No link to it for anyone from now on, and no deleting; every card with it ends. The caller holds the salon's and the
     * owner's rows where there still are any.
     */
    @Transactional
    public boolean lock(UUID picture, UUID shopId, UUID ownerId, WhyLocked why, UUID by) {
        files.lockAway(picture, true);
        boolean now = checks.lock(picture, shopId, ownerId, why, by, now());
        end(shopId, ownerId, picture, null, null, CardPart.PICTURE, CardRefusal.UNSURE);
        return now;
    }

    /** The card this check is about, if it is still the owner's next one; else the check is over. */
    private Optional<Next> hold(CardCheck check) {
        Optional<Next> next = memberships.lockOwner(check.shopId(), check.ownerId())
                ? cards.next(check.shopId(), check.kind()).filter(n -> n.card().id().equals(check.cardId()))
                : Optional.empty();
        if (next.isEmpty()) {
            checks.drop(check.cardId());
        }
        return next;
    }

    private Optional<SalonCard> takenOffLike(Next next) {
        SalonCard c = next.card();
        return cards.takenOff(c.shopId(), c.ownerId()).stream()
                .filter(off -> SalonOwnCards.sharesWhatWasWrong(off, c.content())).findFirst();
    }

    private static CardPart partOf(SalonCard off, Next next) {
        return off.takenOff().reason() == CardOffReason.WORDS || !next.card().content().own() ? CardPart.WORDS
                : CardPart.PICTURE;
    }

    private boolean pass(Next next, boolean madeWithAi, BooleanSupplier write) {
        if (!write.getAsBoolean()) {
            return false;
        }
        SalonCard card = next.card();
        SalonCard before = cards.current(card.shopId(), card.kind()).orElse(null);
        // Changed while it is on: "On since" stays, as in a save
        Instant since = !next.goesOn() ? null : before != null && before.on() ? before.onSince() : now();
        if (!cards.nextPassed(next, since, madeWithAi, now())) {
            throw new IllegalStateException("the next card changed while its salon was held");
        }
        boolean on = cards.current(card.shopId(), card.kind()).filter(own::isOn).isPresent();
        tell(card, partOf(card.content()), on ? "_ON" : "_READY", null);
        return true;
    }

    private boolean refuse(Next next, CardPart part, CardRefusal reason, BooleanSupplier write) {
        if (!write.getAsBoolean()) {
            return false;
        }
        SalonCard card = next.card();
        cards.nextIs(card.id(), SalonCard.Check.REFUSED);
        tellRefused(card, part);
        CardContent c = card.content();
        end(card.shopId(), card.ownerId(), part == CardPart.PICTURE ? c.photoFileId() : null,
                part == CardPart.WORDS ? c.words() : null, card.id(), part, reason);
        return true;
    }

    /** Every other card of the salon with this picture, or these words: refused too, or taken off. */
    private void end(UUID shopId, UUID ownerId, UUID picture, String words, UUID but, CardPart part, CardRefusal reason) {
        for (Next other : cards.next(shopId)) {
            SalonCard card = other.card();
            if (!card.id().equals(but) && has(card, picture, words) && checks.refusedToo(card.id(), part, reason, now())) {
                cards.nextIs(card.id(), SalonCard.Check.REFUSED);
                tellRefused(card, part);
            }
        }
        List<SalonCard> off = cards.endWith(shopId, ownerId, picture, words, part == CardPart.PICTURE ? CardOffReason.PICTURE
                : CardOffReason.WORDS, now());
        if (!off.isEmpty()) {
            notifications.listsChanged(sends.peopleWith(off.stream().map(SalonCard::id).toList()));
            off.stream().filter(SalonCard::current).forEach(c -> notifications.queue(SalonCardDesk.notice(c,
                    part == CardPart.PICTURE ? CardOffReason.PICTURE : CardOffReason.WORDS, now())));
        }
    }

    private static boolean has(SalonCard card, UUID picture, String words) {
        CardContent c = card.content();
        return picture != null && c.own() && picture.equals(c.photoFileId()) || words != null && Objects.equals(words, c.words());
    }

    /** Named after the picture, when there is one: that is what he waits for. */
    private static CardPart partOf(CardContent c) {
        return c.own() ? CardPart.PICTURE : CardPart.WORDS;
    }

    private void tellRefused(SalonCard card, CardPart part) {
        Optional<SalonCard> before = cards.current(card.shopId(), card.kind());
        tell(card, part, "_NO", before.isPresent() ? before.filter(own::isOn).isPresent() ? "earlier" : "same"
                : "wordsOnly." + card.kind().name());
    }

    private void tell(SalonCard card, CardPart part, String what, String meanwhile) {
        boolean visit = card.kind() == CardKind.NEXT_VISIT;
        boolean picture = part == CardPart.PICTURE;
        String type = TYPE + part.name() + what;
        String title = switch (what) {
            case "_ON" -> picture ? "Your photo is on" : "Your card is on";
            case "_READY" -> picture ? "Your photo is ready" : "Your card is ready";
            default -> picture ? "We couldn't use your photo" : "We couldn't use your words";
        };
        String body;
        Map<String, Text> values;
        if (meanwhile == null) {
            body = "_ON".equals(what) ? visit ? "It goes with every come-back reminder." : "It goes with every birthday wish."
                    : "We checked it. Open your card to see when it goes out.";
            values = "_ON".equals(what) ? Map.of("where", Text.of("cardCheck.on." + card.kind().name())) : Map.of();
        } else {
            body = switch (meanwhile) {
                case "earlier" -> "Your earlier card stays on.";
                case "same" -> "Your card stays as it was.";
                default -> visit ? "Your reminder goes with words only for now." : "Your wish goes with words only for now.";
            } + " See why.";
            values = Map.of("now", Text.of("cardCheck." + meanwhile));
        }
        notifications.queue(new Notice(card.ownerId(), type, card.id(), now(), title, body, SalonCardDesk.PAGE, Map.of())
                .in(type, values));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardOffReason;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.repo.CardCheckStore;
import in.apnidukan.salon.repo.CardCheckStore.Taken;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.SalonOwnCardStore.Next;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Writes what came of a check, the AI's and our team's, in one short transaction each. The salon's and the owner's rows are
 * held first, as in a save, so a verdict and "Use this", "Don't use this photo", a closing or a hand-over are one after the
 * other: a verdict on a card that isn't the next one any more writes nothing, and of two verdicts the first one stays. The
 * owner is told in the same transaction, in his language.
 */
@Service
class CardVerdicts {

    static final String TYPE = "SALON_CARD_";

    private final ShopMemberships memberships;
    private final CardCheckStore checks;
    private final SalonOwnCardStore cards;
    private final SalonOwnCards own;
    private final Notifications notifications;
    private final Clock clock;

    CardVerdicts(ShopMemberships memberships, CardCheckStore checks, SalonOwnCardStore cards, SalonOwnCards own,
                 Notifications notifications, Clock clock) {
        this.memberships = memberships;
        this.checks = checks;
        this.cards = cards;
        this.own = own;
        this.notifications = notifications;
        this.clock = clock;
    }

    /** The AI found nothing wrong. False: too late. */
    @Transactional
    public boolean passed(Taken t, CardCheck.By by, boolean madeWithAi) {
        Optional<Next> next = hold(t.check());
        if (next.isEmpty()) {
            return false;
        }
        Optional<SalonCard> off = takenOffLike(next.get());
        if (off.isPresent()) {   // our team took the same thing off meanwhile
            return refuse(next.get(), partOf(off.get(), next.get()), () -> checks.refused(t, CardCheck.By.CODE,
                    partOf(off.get(), next.get()), CardRefusal.OTHER, false, now()));
        }
        return pass(next.get(), madeWithAi, () -> checks.passed(t, by, madeWithAi, now()));
    }

    @Transactional
    public boolean refused(Taken t, CardCheck.By by, CardPart part, CardRefusal reason, boolean locked) {
        return hold(t.check()).filter(n -> refuse(n, part, () -> checks.refused(t, by, part, reason, locked, now())))
                .isPresent();
    }

    /** Our team says yes. False: decided already, or he chose something else. */
    @Transactional
    public boolean teamPassed(CardCheck check, UUID by, boolean madeWithAi) {
        return hold(check).filter(n -> {
            Optional<SalonCard> off = takenOffLike(n);
            if (off.isPresent()) {   // but the same thing was taken off: that is undone first (put-back)
                CardPart part = partOf(off.get(), n);
                return refuse(n, part, () -> checks.teamRefused(check.id(), by, part, CardRefusal.OTHER, now()));
            }
            boolean ai = madeWithAi && n.card().content().photoFileId() != null;
            return pass(n, ai, () -> checks.teamPassed(check.id(), by, ai, now()));
        }).isPresent();
    }

    @Transactional
    public boolean teamRefused(CardCheck check, UUID by, CardPart part, CardRefusal reason) {
        return hold(check).filter(n -> refuse(n, part, () -> checks.teamRefused(check.id(), by, part, reason, now())))
                .isPresent();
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
        if (!cards.nextPassed(next, since, madeWithAi)) {
            throw new IllegalStateException("the next card changed while its salon was held");
        }
        boolean on = cards.current(card.shopId(), card.kind()).filter(own::isOn).isPresent();
        tell(card, partOf(card.content()), on ? "_ON" : "_READY", null);
        return true;
    }

    private boolean refuse(Next next, CardPart part, BooleanSupplier write) {
        if (!write.getAsBoolean()) {
            return false;
        }
        SalonCard card = next.card();
        cards.nextIs(card.id(), SalonCard.Check.REFUSED);
        Optional<SalonCard> before = cards.current(card.shopId(), card.kind());
        tell(card, part, "_NO", before.isPresent() ? before.filter(own::isOn).isPresent() ? "earlier" : "same"
                : "wordsOnly." + card.kind().name());
        return true;
    }

    /** Named after the picture, when there is one: that is what he waits for. */
    private static CardPart partOf(CardContent c) {
        return c.own() ? CardPart.PICTURE : CardPart.WORDS;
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

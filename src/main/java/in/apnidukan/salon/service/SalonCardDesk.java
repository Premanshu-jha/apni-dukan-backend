package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.privacy.Retention;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.salon.api.SalonOwnCardViews.TakenOff;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCard;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCards;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardOffReason;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.SalonOwnCardStore.Seen;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Our team and the salons' own cards: what customers told us about, and taking a card off. Support people and super admins
 * (403 SUPPORT_ONLY otherwise). A card taken off is seen by nobody from that moment, in no message, whether or not it was
 * opened before; the owner is told why, in his language. Who did it is on the card's row, and every change is in the security
 * log (AdminRequestLogFilter).
 */
@Service
public class SalonCardDesk {

    static final String OFF_TYPE = "SALON_CARD_OFF";
    /** The partner app's page of the salon's cards. */
    static final String PAGE = "/salon/cards";
    static final int LISTED = 50;
    private static final Duration OFF_LISTED = Duration.ofDays(30);

    private final UserDirectory users;
    private final ShopDirectory shops;
    private final ShopMemberships memberships;
    private final SalonOwnCardStore store;
    private final CardSendStore sends;
    private final FileRefs files;
    private final Notifications notifications;
    private final CardVerdicts verdicts;
    private final CardHides hides;
    private final Clock clock;

    SalonCardDesk(UserDirectory users, ShopDirectory shops, ShopMemberships memberships, SalonOwnCardStore store, CardSendStore sends,
                  FileRefs files, Notifications notifications, CardVerdicts verdicts, CardHides hides, Clock clock) {
        this.hides = hides;
        this.verdicts = verdicts;
        this.users = users;
        this.shops = shops;
        this.memberships = memberships;
        this.store = store;
        this.sends = sends;
        this.files = files;
        this.notifications = notifications;
        this.clock = clock;
    }

    /**
     * What our team must look at, {@value #LISTED} a page (1, 2, ...): what somebody says isn't right to show first, and every
     * hidden card.
     */
    @Transactional(readOnly = true)
    public TeamCards waiting(UUID adminId, int page) {
        requireSupport(adminId);
        if (page < 1 || page > 1_000) {
            throw SalonCalendar.invalid("page", "must be 1 or more");
        }
        return new TeamCards(views(store.reported((page - 1) * LISTED, LISTED)), store.reported(), page, LISTED);
    }

    /** What our team took off in the last 30 days and can still put back, the latest first. */
    @Transactional(readOnly = true)
    public List<TeamCard> takenOff(UUID adminId) {
        requireSupport(adminId);
        return views(store.takenOffByUs(clock.instant().minus(OFF_LISTED), LISTED));
    }

    /**
     * Nothing wrong with it: off the reported list and its notifications until somebody tells us again. A report that came
     * after the one he looked at keeps it there. A hidden card is seen again. Neither the salon nor who reported is told.
     * Another card that has something of his own that isn't on this one stays as it is.
     * @param lastReport null: the card is hidden, and has no report any more (who told us deleted the account)
     */
    @Transactional
    public TeamCard fine(UUID adminId, UUID cardId, Instant lastReport) {
        SalonCard card = mine(adminId, cardId);
        memberships.lockOwner(card.shopId(), card.ownerId());   // one after the other with hiding it
        Seen seen = store.seen(cardId).orElseThrow(SalonCardDesk::notFound);
        if (lastReport == null && seen.lastReport() != null) {
            throw SalonCalendar.invalid("lastReportAt", "somebody told us about it: read the list again");
        }
        Instant upTo = lastReport != null ? lastReport : seen.card().hiddenAt();
        if (upTo != null) {
            hides.fine(cardId, upTo, adminId, clock.instant().truncatedTo(ChronoUnit.MICROS));
        }
        return view(cardId);
    }

    /** One salon's cards: those now, taken off, or still in someone's messages. */
    @Transactional(readOnly = true)
    public List<TeamCard> ofSalon(UUID adminId, UUID shopId) {
        requireSupport(adminId);
        return views(store.ofSalon(shopId, LISTED));
    }

    /** The same by the salon's code: support people can't look for businesses. 404 SALON_NOT_FOUND. */
    @Transactional(readOnly = true)
    public List<TeamCard> ofSalon(UUID adminId, long shopCode) {
        requireSupport(adminId);
        UUID shopId = shops.findByCode(shopCode).filter(s -> "SALON".equals(s.type())).map(ShopDirectory.ShopCard::id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No salon has this code."));
        return views(store.ofSalon(shopId, LISTED));
    }

    /**
     * Takes the card off everywhere, with every other of this salon that has the same picture or words. Again:
     * nothing changes and nobody is told twice. 404 CARD_NOT_FOUND, 400 when it has no such part.
     */
    @Transactional
    public TeamCard takeOff(UUID adminId, UUID cardId, CardOffReason reason) {
        SalonCard card = mine(adminId, cardId);
        CardContent c = card.content();
        if (reason == CardOffReason.PICTURE && c.photoFileId() == null || reason == CardOffReason.WORDS && c.words() == null
                || reason == CardOffReason.LINK) {
            throw SalonCalendar.invalid("reason", "this card has none");
        }
        memberships.lockOwner(card.shopId(), card.ownerId());   // one after the other with a save of his
        if (find(cardId).takenOff() == null) {
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            List<SalonCard> off = store.takeOff(card, reason, adminId, now);
            if (reason == CardOffReason.PICTURE && c.own()) {
                files.keepAway(c.photoFileId(), now.plus(Retention.EVIDENCE));
            }
            notifications.listsChanged(sends.peopleWith(off.stream().map(SalonCard::id).toList()));
            // He is told of a card he has now; one he had already changed himself needs nothing from him
            List<Notice> told = off.stream().filter(SalonCard::current).map(o -> notice(o, reason, now)).toList();
            if (!told.isEmpty()) {
                notifications.queueAll(told);
            }
        }
        return view(cardId);
    }

    /** Off everywhere, and nobody gets a link to its picture any more. Own pictures only. Returns the picture. */
    @Transactional
    public UUID lock(UUID adminId, UUID cardId) {
        SalonCard card = mine(adminId, cardId);
        if (!card.content().own()) {
            throw SalonCalendar.invalid("cardId", "isn't an own picture; one of the salon's own photos is locked in Salon checks, on the "
                    + "salon's page");
        }
        takeOff(adminId, cardId, CardOffReason.PICTURE);
        verdicts.lock(CardCheck.LockedKind.CARD, card.content().photoFileId(), card.shopId(), card.ownerId(), CardCheck.WhyLocked.TEAM, adminId,
                clock.instant().plus(Retention.EVIDENCE));
        return card.content().photoFileId();
    }

    @Transactional(readOnly = true)
    public TeamCard card(UUID adminId, UUID cardId) {
        requireSupport(adminId);
        return view(cardId);
    }

    /** Its photo was made with AI, somebody told us: every card of the salon with it says so from now on. */
    @Transactional
    public TeamCard madeWithAi(UUID adminId, UUID cardId) {
        SalonCard card = mine(adminId, cardId);
        if (card.content().photoFileId() == null) {
            throw SalonCalendar.invalid("cardId", "this card has no photo");
        }
        memberships.lockOwner(card.shopId(), card.ownerId());
        notifications.listsChanged(sends.peopleWith(store.markMadeWithAi(card.shopId(), card.content().photoFileId())));
        return view(cardId);
    }

    /** Undoes a wrong take-off, and all that went with it; what was told us of it was wrong too. The owner turns the card on again himself. */
    @Transactional
    public TeamCard putBack(UUID adminId, UUID cardId) {
        SalonCard card = mine(adminId, cardId);
        memberships.lockOwner(card.shopId(), card.ownerId());
        SalonCard now = find(cardId);
        if (now.takenOff() != null) {
            if (now.content().photoFileId() != null && store.lockedPicture(now.content().photoFileId())) {
                throw new ApiException(HttpStatus.CONFLICT, "PICTURE_LOCKED",
                        "Its picture is locked. Only a super admin can end that, by the written procedure.");
            }
            if (now.content().own()) {
                files.useAgain(now.content().photoFileId());
            }
            hides.putBack(store.putBack(now), adminId, clock.instant().truncatedTo(ChronoUnit.MICROS));
        }
        return view(cardId);
    }

    static Notice notice(SalonCard c, CardOffReason reason, Instant now) {
        String why = switch (reason) {
            case PICTURE -> "its picture isn't right to show";
            case WORDS -> "its words aren't right to show";
            case LINK -> "the video or page it links to isn't right to show";
            case RULES -> "it goes against Clozest's rules for cards";
        };
        return new Notice(c.ownerId(), OFF_TYPE, c.id(), now, "We took your card off",
                switch (c.kind()) {
                    case NEXT_VISIT -> "Your card for the next visit";
                    case BIRTHDAY -> "Your birthday card";
                } + " doesn't go out any more: " + why
                        + ". Choose another one, or write to us if this is a mistake.", PAGE, Map.of())
                .in(OFF_TYPE, Map.of("card", Text.of(switch (c.kind()) {
                    case NEXT_VISIT -> "card.nextVisit";
                    case BIRTHDAY -> "card.birthday";
                }),
                        "reason", Text.of("cardOff." + reason.name())));
    }

    private void requireSupport(UUID adminId) {
        if (!users.teamRole(adminId).handlesTickets()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPPORT_ONLY", "Only support can do this.");
        }
    }

    /** For a decision: 403 SUPPORT_ONLY; OWN_SHOP for a card of the salon they belong to. */
    private SalonCard mine(UUID adminId, UUID cardId) {
        requireSupport(adminId);
        SalonCard card = find(cardId);
        OwnShop.refuse(memberships, adminId, card.shopId());
        return card;
    }

    private SalonCard find(UUID cardId) {
        return store.find(cardId).orElseThrow(SalonCardDesk::notFound);
    }

    private TeamCard view(UUID cardId) {
        return views(List.of(store.seen(cardId).orElseThrow(SalonCardDesk::notFound))).get(0);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "CARD_NOT_FOUND", "No such card.");
    }

    private List<TeamCard> views(List<Seen> found) {
        List<UUID> photos = found.stream().map(s -> s.card().content().photoFileId()).filter(Objects::nonNull).distinct()
                .toList();
        Map<UUID, String> urls = photos.isEmpty() ? Map.of() : files.teamLinks(photos, false);
        return found.stream().map(s -> {
            SalonCard c = s.card();
            CardContent x = c.content();
            return new TeamCard(c.id(), c.shopId(), s.salonName(), s.shopCode(), c.kind(), x.design(), x.line(), x.words(),
                    x.photoFileId() == null ? null : urls.get(x.photoFileId()), x.madeWithAi(), null, c.current(), c.on(),
                    c.createdAt(), TakenOff.of(c.takenOff()), s.reports(), s.lastReport(), s.fineAt(), c.hiddenAt());
        }).toList();
    }
}

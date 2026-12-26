package in.apnidukan.salon.service;

import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.api.SalonOwnCardViews.LockedPicture;
import in.apnidukan.salon.api.SalonOwnCardViews.Refused;
import in.apnidukan.salon.api.SalonOwnCardViews.StoppedSalon;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCard;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCheck;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamChecks;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamPicture;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.repo.CardCheckStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.SalonOwnCardStore.Seen;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * "A person must decide": own card pictures and words the check left to our team, and the salons stopped after too many
 * refusals. Support people and super admins (403 SUPPORT_ONLY). Every change is in the security log
 * (AdminRequestLogFilter), and who decided is on the check.
 */
@Service
public class CardCheckDesk {

    static final int LISTED = 50;

    private final UserDirectory users;
    private final ShopMemberships memberships;
    private final CardCheckStore checks;
    private final SalonOwnCardStore cards;
    private final CardVerdicts verdicts;
    private final SalonCardDesk desk;
    private final CardCheckBudget budget;
    private final CardCheckSettings settings;
    private final ObjectProvider<CardChecker> checker;
    private final FileRefs files;
    private final Clock clock;

    CardCheckDesk(UserDirectory users, ShopMemberships memberships, CardCheckStore checks, SalonOwnCardStore cards, CardVerdicts verdicts,
                  SalonCardDesk desk, CardCheckBudget budget, CardCheckSettings settings, ObjectProvider<CardChecker> checker, FileRefs files,
                  Clock clock) {
        this.users = users;
        this.memberships = memberships;
        this.checks = checks;
        this.cards = cards;
        this.verdicts = verdicts;
        this.desk = desk;
        this.budget = budget;
        this.settings = settings;
        this.checker = checker;
        this.files = files;
        this.clock = clock;
    }

    public TeamChecks list(UUID adminId) {
        requireSupport(adminId);
        CardCheckStore.Day day = checks.day(budget.today());
        List<LockedPicture> locked = superAdmin(adminId) ? checks.locked(LISTED).stream()
                .map(l -> new LockedPicture(l.picture(), l.shopId(), l.salonName(), l.shopCode(), l.why(), l.at(),
                        l.storageKey(), l.kind(), l.ticketNumber(), l.keptUntil())).toList() : List.of();
        return new TeamChecks(settings.on() && checker.getIfAvailable() != null, views(checks.forTeam(LISTED)),
                checks.stopped(now().minus(CardChecks.MONTH), CardChecks.STOP_AT, LISTED).stream()
                        .map(s -> new StoppedSalon(s.shopId(), s.salonName(), s.shopCode(), s.refusals(), s.locked()))
                        .toList(), locked,
                BigDecimal.valueOf(day.spentMicros(), 6), settings.usdPerDay(), day.limitReached(), day.problem());
    }

    public TeamCheck one(UUID adminId, UUID id) {
        requireSupport(adminId);
        open(id);
        return views(List.of(id)).stream().findFirst().orElseThrow(CardCheckDesk::over);
    }

    /** The picture of one the list doesn't show. */
    public TeamPicture show(UUID adminId, UUID id) {
        requireSupport(adminId);
        CardCheck check = open(id);
        UUID photo = cards.find(check.cardId()).map(c -> c.content().photoFileId()).orElseThrow(CardCheckDesk::over);
        return new TeamPicture(files.teamLinks(List.of(photo), false).get(photo));
    }

    public TeamChecks lock(UUID adminId, UUID id) {
        requireSupport(adminId);
        CardCheck check = mine(adminId, id);
        if (check.picture() == null) {
            throw SalonCalendar.invalid("id", "has no own picture");
        }
        if (!verdicts.teamLocked(check, adminId)) {
            throw over();
        }
        budget.lockedEmail(CardCheck.LockedKind.CARD, CardCheck.WhyLocked.TEAM, check.picture());
        return list(adminId);
    }

    /** The same from a card customers have. */
    public TeamCard lockCard(UUID adminId, UUID cardId) {
        UUID picture = desk.lock(adminId, cardId);
        budget.lockedEmail(CardCheck.LockedKind.CARD, CardCheck.WhyLocked.TEAM, picture);
        return desk.card(adminId, cardId);
    }

    /**
     * The lock ends; the picture stays refused, and its owner may ask about it. One that was up stays out of use until its time is over
     * (Retention.EVIDENCE), and then erases itself.
     */
    @Transactional
    public TeamChecks unlock(UUID adminId, UUID pictureId, String why) {
        if (!superAdmin(adminId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPER_ADMIN_ONLY", "Only a super admin can do this.");
        }
        checks.lockedShop(pictureId).ifPresent(shopId -> OwnShop.refuse(memberships, adminId, shopId));
        if (!checks.unlock(pictureId, adminId, why.strip(), now())) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_LOCKED", "This picture isn't locked.");
        }
        files.lockAway(pictureId, false);
        checks.keptUntil(pictureId).ifPresent(until -> files.keepAway(pictureId, until.isBefore(now()) ? now() : until));
        if (files.find(pictureId).isEmpty()) {   // its salon was handed over or closed meanwhile: deleted in a year, as the rest
            checks.lockedKey(pictureId).ifPresent(key -> files.holdBytes(key, false));
        }
        return list(adminId);
    }

    private boolean superAdmin(UUID adminId) {
        return users.teamRole(adminId) == TeamRole.SUPER_ADMIN;
    }

    public TeamChecks yes(UUID adminId, UUID id, boolean madeWithAi) {
        requireSupport(adminId);
        return switch (verdicts.teamPassed(mine(adminId, id), adminId, madeWithAi)) {
            case DONE -> list(adminId);
            case OVER -> throw over();
            case TAKEN_OFF -> throw new ApiException(HttpStatus.CONFLICT, "CARD_TAKEN_OFF",
                    "Our team took a card with the same off, so this one can't go on. Put that back first.");
        };
    }

    public TeamChecks no(UUID adminId, UUID id, CardPart part, CardRefusal reason) {
        requireSupport(adminId);
        CardCheck check = mine(adminId, id);
        if (part == CardPart.CARD || (part == CardPart.PICTURE ? check.picture() == null : !check.words())) {
            throw SalonCalendar.invalid("part", "wasn't to be checked");
        }
        if (!reason.of(part)) {
            throw SalonCalendar.invalid("reason", "isn't one for this part");
        }
        if (!verdicts.teamRefused(check, adminId, part, reason)) {
            throw over();
        }
        return list(adminId);
    }

    public TeamChecks allow(UUID adminId, UUID shopId) {
        requireSupport(adminId);
        if (!cards.isShop(shopId)) {
            throw ApiException.notFound("Salon");
        }
        OwnShop.refuse(memberships, adminId, shopId);
        if (cards.ownerOf(shopId).filter(owner -> checks.anyLocked(shopId, owner)).isPresent()) {
            throw new ApiException(HttpStatus.CONFLICT, "SALON_LOCKED",
                    "A picture is locked. Only a super admin can end that, by the written procedure.");
        }
        checks.allow(shopId, adminId, now());
        return list(adminId);
    }

    /** For a decision: never about the salon they belong to (403 OWN_SHOP). */
    private CardCheck mine(UUID adminId, UUID id) {
        CardCheck check = open(id);
        OwnShop.refuse(memberships, adminId, check.shopId());
        return check;
    }

    private CardCheck open(UUID id) {
        CardCheck check = checks.find(id).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CHECK_NOT_FOUND",
                "No such check."));
        if (check.state() != CardCheck.State.PERSON) {
            throw over();
        }
        return check;
    }

    private static ApiException over() {
        return new ApiException(HttpStatus.CONFLICT, "CHECK_OVER",
                "This was decided already, or the owner chose something else.");
    }

    private void requireSupport(UUID adminId) {
        if (!users.teamRole(adminId).handlesTickets()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPPORT_ONLY", "Only support can do this.");
        }
    }

    /** At most {@link #LISTED}, in the same order; one whose card went meanwhile is left out. */
    private List<TeamCheck> views(List<UUID> ids) {
        Map<UUID, CardCheck> found = (ids.isEmpty() ? List.<CardCheck>of() : checks.find(ids)).stream().collect(
                Collectors.toMap(CardCheck::id, c -> c));
        Map<UUID, Seen> seen = cards.seen(found.values().stream().map(CardCheck::cardId).toList());
        List<UUID> photos = seen.values().stream().map(s -> s.card().content().photoFileId()).filter(Objects::nonNull)
                .distinct().toList();
        Map<UUID, String> urls = photos.isEmpty() ? Map.of() : files.teamLinks(photos, false);
        List<TeamCheck> out = new ArrayList<>();
        for (UUID id : ids) {
            CardCheck c = found.get(id);
            Seen s = c == null ? null : seen.get(c.cardId());
            if (s == null) {
                continue;
            }
            CardContent x = s.card().content();
            List<CardPart> parts = new ArrayList<>();
            if (c.picture() != null) {
                parts.add(CardPart.PICTURE);
            }
            if (c.words()) {
                parts.add(CardPart.WORDS);
            }
            boolean hidden = hidden(c);
            out.add(new TeamCheck(c.id(), c.shopId(), s.salonName(), s.shopCode(), c.kind(), c.whyPerson(),
                    c.reason() == null ? null : new Refused(c.part(), c.reason()), parts,
                    x.photoFileId() == null || hidden ? null : urls.get(x.photoFileId()), hidden, x.words(), x.madeWithAi(), c.createdAt(),
                    c.personSince()));
        }
        return out;
    }

    /** Not to be met by surprise: nobody looked at it yet, or it was found indecent or violent. */
    private static boolean hidden(CardCheck c) {
        return c.picture() != null && (c.whyPerson() == CardCheck.WhyPerson.NO_ANSWER || c.reason() == CardRefusal.SEXUAL
                || c.reason() == CardRefusal.VIOLENT || c.reason() == CardRefusal.UNSURE);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

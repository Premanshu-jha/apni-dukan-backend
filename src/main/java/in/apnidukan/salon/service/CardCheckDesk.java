package in.apnidukan.salon.service;

import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.api.SalonOwnCardViews.Refused;
import in.apnidukan.salon.api.SalonOwnCardViews.StoppedSalon;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamCheck;
import in.apnidukan.salon.api.SalonOwnCardViews.TeamChecks;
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

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
    private final CardCheckStore checks;
    private final SalonOwnCardStore cards;
    private final CardVerdicts verdicts;
    private final CardCheckBudget budget;
    private final CardCheckSettings settings;
    private final ObjectProvider<CardChecker> checker;
    private final FileRefs files;
    private final Clock clock;

    CardCheckDesk(UserDirectory users, CardCheckStore checks, SalonOwnCardStore cards, CardVerdicts verdicts,
                  CardCheckBudget budget, CardCheckSettings settings, ObjectProvider<CardChecker> checker, FileRefs files,
                  Clock clock) {
        this.users = users;
        this.checks = checks;
        this.cards = cards;
        this.verdicts = verdicts;
        this.budget = budget;
        this.settings = settings;
        this.checker = checker;
        this.files = files;
        this.clock = clock;
    }

    public TeamChecks list(UUID adminId) {
        requireSupport(adminId);
        CardCheckStore.Day day = checks.day(budget.today());
        return new TeamChecks(settings.on() && checker.getIfAvailable() != null, views(checks.forTeam(LISTED)),
                checks.stopped(now().minus(CardChecks.MONTH), CardChecks.STOP_AT, LISTED).stream()
                        .map(s -> new StoppedSalon(s.shopId(), s.salonName(), s.shopCode(), s.refusals(), s.locked()))
                        .toList(),
                BigDecimal.valueOf(day.spentMicros(), 6), settings.usdPerDay(), day.limitReached(), day.problem());
    }

    public TeamCheck one(UUID adminId, UUID id) {
        requireSupport(adminId);
        open(id);
        return views(List.of(id)).stream().findFirst().orElseThrow(CardCheckDesk::over);
    }

    public TeamChecks yes(UUID adminId, UUID id, boolean madeWithAi) {
        requireSupport(adminId);
        if (!verdicts.teamPassed(open(id), adminId, madeWithAi)) {
            throw over();
        }
        return list(adminId);
    }

    public TeamChecks no(UUID adminId, UUID id, CardPart part, CardRefusal reason) {
        requireSupport(adminId);
        CardCheck check = open(id);
        if (part == CardPart.PICTURE ? check.picture() == null : !check.words()) {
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
        checks.allow(shopId, adminId, now());
        return list(adminId);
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
        Map<UUID, CardCheck> found = ids.stream().map(checks::find).flatMap(Optional::stream)
                .collect(Collectors.toMap(CardCheck::id, c -> c));
        Map<UUID, Seen> seen = cards.seen(found.values().stream().map(CardCheck::cardId).toList());
        List<UUID> photos = seen.values().stream().map(s -> s.card().content().photoFileId()).filter(Objects::nonNull)
                .distinct().toList();
        Map<UUID, String> urls = photos.isEmpty() ? Map.of() : files.links(photos);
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
            out.add(new TeamCheck(c.id(), c.shopId(), s.salonName(), s.shopCode(), c.kind(), c.whyPerson(),
                    c.reason() == null ? null : new Refused(c.part(), c.reason()), parts,
                    x.photoFileId() == null ? null : urls.get(x.photoFileId()), x.words(), x.madeWithAi(), c.createdAt(),
                    c.personSince()));
        }
        return out;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

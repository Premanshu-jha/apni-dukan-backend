package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.PriceAnswerViews.PriceCheckStep;
import in.apnidukan.salon.api.PriceAnswerViews.PriceSalon;
import in.apnidukan.salon.api.PriceAnswerViews.PriceVisit;
import in.apnidukan.salon.repo.PriceAnswerStore;
import in.apnidukan.salon.repo.SalonPageStore;
import in.apnidukan.salon.repo.SalonPageStore.Decision;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Salons where several customers say they paid more than their booking said (403 SUPPORT_ONLY): three or more people, and at least 1 in
 * 10 answers, within 30 days. It is a question to the owner, never proof: nothing happens to a salon by itself. Our team asks him
 * without names, and even our team isn't shown who answered.
 */
@Service
public class PriceAnswerDesk {

    public static final Duration WITHIN = Duration.ofDays(30);
    static final int LISTED = 50;
    static final int VISITS = 20;
    static final String PRICES = "PRICES";

    private final SalonPageDesk desk;
    private final PriceAnswerStore answers;
    private final SalonPageStore pages;
    private final PriceNotices notices;
    private final Clock clock;

    PriceAnswerDesk(SalonPageDesk desk, PriceAnswerStore answers, SalonPageStore pages, PriceNotices notices, Clock clock) {
        this.desk = desk;
        this.answers = answers;
        this.pages = pages;
        this.notices = notices;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<PriceSalon> waiting(UUID adminId, int page) {
        desk.requireSupport(adminId);
        int skip = SalonPageDesk.skip(page);
        Instant since = now().minus(WITHIN);
        return answers.forTeam(since, skip, LISTED).stream().map(s -> new PriceSalon(s.shopId(), s.name(), s.shopCode(), s.people(), s.yes(),
                s.answers(), s.asked(), answers.visits(s.shopId(), since, VISITS).stream().map(v -> new PriceVisit(v.bookingId(),
                v.bookingNo(), v.startsAt(), v.pricePaise(), v.services())).toList(), desk.decided(pages.decisions(s.shopId(), LISTED)
                .stream().filter(d -> PRICES.equals(d.about())).toList()))).toList();
    }

    /** 409 PRICES_OVER: somebody else decided, or it isn't on the list any more. */
    @Transactional
    public List<PriceSalon> step(UUID adminId, UUID shopId, PriceCheckStep what, String note) {
        desk.requireMayDecide(adminId, shopId);
        Instant now = now();
        pages.lockDecisions(shopId);
        PriceAnswerStore.Salon waits = answers.forTeam(now.minus(WITHIN), 0, Integer.MAX_VALUE).stream().filter(s -> s.shopId().equals(shopId)
                && (what != PriceCheckStep.ASKED || s.asked() == null)).findFirst().orElseThrow(() -> new ApiException(HttpStatus.CONFLICT,
                "PRICES_OVER", "Someone else decided this."));
        answers.checked(shopId, what.name(), adminId, now);
        pages.decided(shopId, new Decision(PRICES, null, what.name(), adminId, note, now));
        if (what == PriceCheckStep.EXPLAINED && waits.asked() != null) {
            notices.paidMoreSettled(shopId, now);   // only who was asked: the others never heard of it
        }
        return waiting(adminId, 1);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

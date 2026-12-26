package in.apnidukan.salon.service;

import in.apnidukan.common.context.NumberNeeded;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.salon.api.PublicNumberViews.Bookings;
import in.apnidukan.salon.api.PublicNumberViews.NumberToCall;
import in.apnidukan.salon.api.SalonPageViews.Decided;
import in.apnidukan.salon.api.SalonPageViews.TeamWomen;
import in.apnidukan.salon.api.SalonPageViews.TeamWords;
import in.apnidukan.salon.api.SalonPageViews.TickedWoman;
import in.apnidukan.salon.api.SalonPageViews.WaitingCounts;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.PageCheck;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.PriceAnswerStore;
import in.apnidukan.salon.repo.PublicNumberStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.SalonPageStore;
import in.apnidukan.salon.repo.SalonPageStore.Decision;
import in.apnidukan.salon.repo.SalonPageStore.Row;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * "Salon checks" for support people and super admins (403 SUPPORT_ONLY): own words the check left to a person, and "women staff"
 * after a complaint. One credible complaint hides it at once, and our team says which are credible: customers tell us in the chat.
 * Every decision is kept with who and when (salon_page_decisions); the owner is told what happened, never who told us.
 */
@Service
public class SalonPageDesk {

    static final int LISTED = 50;
    static final String WOMEN = "WOMEN";

    private final UserDirectory users;
    private final ShopDirectory shops;
    private final ShopMemberships memberships;
    private final AppointmentStore appointments;
    private final SalonPageStore pages;
    private final PageCheckStore checks;
    private final PageVerdicts verdicts;
    private final SalonOwnCardStore owners;
    private final PublicNumberStore numbers;
    private final NumberNeeded needed;
    private final WorkPhotoStore photos;
    private final PriceAnswerStore prices;
    private final Notifications notifications;
    private final Clock clock;

    SalonPageDesk(UserDirectory users, ShopDirectory shops, ShopMemberships memberships, AppointmentStore appointments,
                  SalonPageStore pages, PageCheckStore checks, PageVerdicts verdicts, SalonOwnCardStore owners,
                  PublicNumberStore numbers, NumberNeeded needed, WorkPhotoStore photos, PriceAnswerStore prices,
                  Notifications notifications, Clock clock) {
        this.users = users;
        this.shops = shops;
        this.memberships = memberships;
        this.appointments = appointments;
        this.pages = pages;
        this.checks = checks;
        this.verdicts = verdicts;
        this.owners = owners;
        this.numbers = numbers;
        this.needed = needed;
        this.photos = photos;
        this.prices = prices;
        this.notifications = notifications;
        this.clock = clock;
    }

    public WaitingCounts counts(UUID adminId) {
        requireSupport(adminId);
        WorkPhotoStore.Counts photo = photos.waiting();
        return new WaitingCounts(photo.reported() + photo.checks(), checks.openWords(), pages.womenHidden(), numbers.waiting(),
                prices.forTeam(now().minus(PriceAnswerDesk.WITHIN), 0, Integer.MAX_VALUE).size());
    }

    /** How many of a list come before this page of {@value #LISTED}. What our team decides leaves the list, so it reads page 1 again after that. */
    static int skip(int page) {
        if (page < 1 || page > 1_000) {
            throw SalonCalendar.invalid("page", "must be from 1 to 1000");
        }
        return (page - 1) * LISTED;
    }

    // ---------- own words ----------

    /** The longest waiting first, {@value #LISTED} a page. */
    public List<TeamWords> words(UUID adminId, int page) {
        requireSupport(adminId);
        return checks.wordsForTeam(skip(page), LISTED).stream().map(w -> new TeamWords(w.check().id(), w.check().shopId(), w.salonName(), w.shopCode(),
                w.words(), w.check().whyPerson(), w.check().personSince())).toList();
    }

    /** 404 CHECK_NOT_FOUND; 409 CHECK_OVER: decided, or he wrote something else. */
    public List<TeamWords> wordsYes(UUID adminId, UUID id) {
        requireSupport(adminId);
        if (!verdicts.teamPassed(mine(adminId, id), adminId)) {
            throw over();
        }
        return words(adminId, 1);
    }

    public List<TeamWords> wordsNo(UUID adminId, UUID id, CardRefusal why) {
        requireSupport(adminId);
        if (!why.of(CardPart.WORDS)) {
            throw SalonCalendar.invalid("reason", "isn't one for words");
        }
        if (!verdicts.teamRefused(mine(adminId, id), adminId, why)) {
            throw over();
        }
        return words(adminId, 1);
    }

    private PageCheck mine(UUID adminId, UUID id) {
        PageCheck c = open(id);
        OwnShop.refuse(memberships, adminId, c.shopId());
        return c;
    }

    private PageCheck open(UUID id) {
        PageCheck c = checks.find(id).filter(PageCheck::words).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CHECK_NOT_FOUND",
                "No such check."));
        if (c.state() != CardCheck.State.PERSON) {
            throw over();
        }
        return c;
    }

    static ApiException over() {
        return new ApiException(HttpStatus.CONFLICT, "CHECK_OVER", "Someone else decided this, or the owner changed it.");
    }

    // ---------- women staff ----------

    /** Hidden ones, the longest first, then those we took it off from, {@value #LISTED} a page. */
    public List<TeamWomen> women(UUID adminId, int page) {
        requireSupport(adminId);
        List<Row> rows = pages.womenForTeam(skip(page), LISTED);
        Map<UUID, ShopDirectory.ShopCard> cards = rows.isEmpty() ? Map.of() : shops.findAll(rows.stream().map(Row::shopId).toList());
        return rows.stream().filter(r -> cards.containsKey(r.shopId())).map(r -> view(r, cards.get(r.shopId()))).toList();
    }

    /** One salon's, whatever its state. 404 SALON_NOT_FOUND. */
    public TeamWomen women(UUID adminId, UUID shopId) {
        requireSupport(adminId);
        return view(pages.of(shopId), salon(shopId));
    }

    /** One credible complaint: customers don't see it, and can't filter by it, until we decided. 409 WOMEN_STAFF_OVER: it isn't on. */
    @Transactional
    public TeamWomen hideWomen(UUID adminId, UUID shopId, String words) {
        return decide(adminId, shopId, "HIDDEN", words, () -> pages.womenHide(shopId, words, now()), "SALON_WOMEN_STAFF_HIDDEN",
                "\"Women staff\" is hidden for now", "A customer told us no woman could serve her. Our team looks at it. Write us your side.");
    }

    /** It is true: shown again. Also ends a stop: the owner may tick again. */
    @Transactional
    public TeamWomen womenBack(UUID adminId, UUID shopId) {
        return decide(adminId, shopId, "BACK", null, () -> pages.womenBack(shopId), "SALON_WOMEN_STAFF_BACK",
                "\"Women staff\" is fine", "We looked at it. You can show it on your page.");
    }

    /** It isn't: the ticks go, and he can't tick again until we allow it. */
    @Transactional
    public TeamWomen takeWomenOff(UUID adminId, UUID shopId, String note) {
        return decide(adminId, shopId, "TAKEN_OFF", note, () -> pages.womenStop(shopId), "SALON_WOMEN_STAFF_OFF",
                "We took \"Women staff\" off your page", "Customers don't see it any more. Write to us if this is a mistake.");
    }

    private TeamWomen decide(UUID adminId, UUID shopId, String what, String note, BooleanSupplier change, String type, String title,
                             String body) {
        requireMayDecide(adminId, shopId);
        ShopDirectory.ShopCard salon = salon(shopId);
        appointments.lockSalonCalendar(shopId);
        if (!change.getAsBoolean()) {
            throw new ApiException(HttpStatus.CONFLICT, "WOMEN_STAFF_OVER", "Someone else decided this, or the owner changed it.");
        }
        pages.decided(shopId, new Decision(WOMEN, null, what, adminId, note, now()));
        tellOwner(shopId, type, title, body, PageVerdicts.PAGE);
        return view(pages.of(shopId), salon);
    }

    private void tellOwner(UUID shopId, String type, String title, String body, String url) {
        tellOwner(shopId, type, title, body, type, url);
    }

    /** @param text its key in notices/*.properties */
    void tellOwner(UUID shopId, String type, String title, String body, String text, String url) {
        owners.ownerOf(shopId).filter(owner -> memberships.lockOwner(shopId, owner)).ifPresent(owner -> notifications.queue(new Notice(
                owner, type, shopId, now(), title, body, url, Map.of()).in(text, Map.of())));
    }

    // ---------- landlines ----------

    /** Landlines an owner wants customers to call, which can't get a code: called once by us. Who loses bookings soonest comes first. */
    public List<NumberToCall> numbers(UUID adminId, int page) {
        requireSupport(adminId);
        int skip = skip(page);
        LocalDate day = needed.everybodyFrom().orElse(null);
        return numbers.toCall(needed, skip, LISTED).stream().map(n -> {
            boolean ahead = n.urgency() == PublicNumberStore.Urgency.UNTIL_THE_DAY && day != null;
            return new NumberToCall(n.shopId(), n.salonName(), n.shopCode(), n.number(), n.since(), ahead ? Bookings.STOP_ON_A_DAY
                    : n.urgency() == PublicNumberStore.Urgency.STOPPED ? Bookings.STOPPED : Bookings.ON, ahead ? day : null,
                    n.number().matches("0[6-9][0-9]{9}"));
        }).toList();
    }

    /** We called it. @param his it is the salon's: customers see it from now on; else he chooses again */
    @Transactional
    public List<NumberToCall> called(UUID adminId, UUID shopId, String number, boolean his) {
        requireMayDecide(adminId, shopId);
        if (!(his ? numbers.confirmedLandline(shopId, number, adminId, now()) : numbers.refused(shopId, number))) {
            throw new ApiException(HttpStatus.CONFLICT, "NUMBER_CHANGED", "Someone else decided this, or the owner chose another number.");
        }
        pages.decided(shopId, new Decision("NUMBER", null, his ? "CONFIRMED" : "NOT_THEIRS", adminId, null, now()));
        if (his) {
            tellOwner(shopId, "SALON_NUMBER_ON", "Your landline is confirmed", "Customers can call it from your salon's page.",
                    PageVerdicts.PAGE);
        } else {
            tellOwner(shopId, "SALON_NUMBER_NO", "We couldn't confirm your landline", "We called it and didn't reach your salon. Choose the "
                    + "number again.", PageVerdicts.PAGE);
        }
        return numbers(adminId, 1);
    }

    private TeamWomen view(Row r, ShopDirectory.ShopCard salon) {
        List<TickedWoman> women = pages.ticked(r.shopId()).stream().map(t -> new TickedWoman(t.staffId(), t.name(), t.saidYesAt())).toList();
        List<Decision> decisions = pages.decisions(r.shopId(), LISTED).stream().filter(d -> WOMEN.equals(d.about())).toList();
        return new TeamWomen(r.shopId(), salon.name(), salon.category(), SalonPages.state(r), women, r.womenComplaint(), r.womenHiddenAt(),
                r.womenReply(), r.womenRepliedAt(), decided(decisions));
    }

    /** With the names of who decided. */
    List<Decided> decided(List<Decision> decisions) {
        Map<UUID, Person> team = decisions.isEmpty() ? Map.of() : users.find(decisions.stream().map(Decision::by).filter(Objects::nonNull)
                .distinct().toList());
        return decisions.stream().map(d -> new Decided(d.about(), d.item(), d.decision(), team.containsKey(d.by())
                ? team.get(d.by()).name() : null, d.note(), d.at())).toList();
    }

    // ---------- shared ----------

    ShopDirectory.ShopCard salon(UUID shopId) {
        return shops.find(shopId).filter(s -> "SALON".equals(s.type())).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "SALON_NOT_FOUND", "No such salon."));
    }

    /** 403 SUPPORT_ONLY; OWN_SHOP: nobody decides about the salon they own or work in. */
    void requireMayDecide(UUID adminId, UUID shopId) {
        requireSupport(adminId);
        OwnShop.refuse(memberships, adminId, shopId);
    }

    void requireSupport(UUID adminId) {
        if (!users.teamRole(adminId).handlesTickets()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPPORT_ONLY", "Only support can do this.");
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

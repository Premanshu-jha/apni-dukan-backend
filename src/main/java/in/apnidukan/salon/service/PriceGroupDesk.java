package in.apnidukan.salon.service;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.ShopMemberships.Membership;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.text.TextCleaner.TextField;
import in.apnidukan.salon.api.PriceGroupViews.AskedPrice;
import in.apnidukan.salon.api.PriceGroupViews.CountedService;
import in.apnidukan.salon.api.PriceGroupViews.FromService;
import in.apnidukan.salon.api.PriceGroupViews.HistoryLine;
import in.apnidukan.salon.api.PriceGroupViews.Next;
import in.apnidukan.salon.api.PriceGroupViews.NoteView;
import in.apnidukan.salon.api.PriceGroupViews.PriceGroupView;
import in.apnidukan.salon.api.PriceGroupViews.PriceSuggestion;
import in.apnidukan.salon.api.PriceGroupViews.Ranges;
import in.apnidukan.salon.api.PriceGroupViews.TeamPriceGroup;
import in.apnidukan.salon.api.PriceGroupViews.WaitingNote;
import in.apnidukan.salon.api.PriceGroupViews.WaitingNotes;
import in.apnidukan.salon.domain.CommonService;
import in.apnidukan.salon.domain.PriceGroupRule;
import in.apnidukan.salon.domain.PriceGroupRule.Result;
import in.apnidukan.salon.domain.PriceGroupState;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.PriceGroupStore;
import in.apnidukan.salon.repo.PriceGroupStore.Event;
import in.apnidukan.salon.repo.PriceGroupStore.Note;
import in.apnidukan.salon.repo.PriceGroupStore.Salon;
import in.apnidukan.salon.repo.PriceGroupStore.Suggestion;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static in.apnidukan.common.text.TextCleaner.clean;

/**
 * A salon's price group for people: what its owner reads and tells us, and what our team decides. How it follows the prices is
 * SalonPriceGroups'. (Apart from it, because the shops module calls that one, and this one asks the shops module who somebody is.)
 */
@Service
public class PriceGroupDesk {

    private static final TextField WORDS = new TextField("words", 2, 500);
    private static final TextField REASON = new TextField("reason", 2, 300);
    static final int NOTES_PAGE = 20;
    private static final int HISTORY = 50;
    /** PriceGroupJob runs every hour: a salon moves at most this long after its 30 days. */
    private static final Duration JOB_EVERY = Duration.ofHours(1);

    private final PriceGroupStore store;
    private final ShopMemberships memberships;
    private final UserDirectory users;
    private final PriceNotices notices;
    private final Clock clock;

    public PriceGroupDesk(PriceGroupStore store, ShopMemberships memberships, UserDirectory users, PriceNotices notices,
                          Clock clock) {
        this.store = store;
        this.memberships = memberships;
        this.users = users;
        this.notices = notices;
        this.clock = clock;
    }

    // ---------- the owner ----------

    @Transactional(readOnly = true)
    public PriceGroupView mine(UUID userId) {
        return view(salonOf(userId));
    }

    /** "My prices are right, the group isn't": one note waits for each salon; told again, the new words take its place. */
    @Transactional
    public PriceGroupView tellUs(UUID userId, String words) {
        Salon salon = salonOf(userId);
        store.tell(salon.id(), clean(WORDS, words), userId, now());
        return view(salon);
    }

    /** The "Levels are gone" card was shown. */
    @Transactional
    public void levelsGoneSeen(UUID userId) {
        UUID shopId = salonOf(userId).id();
        store.lock(shopId);
        store.state(shopId).filter(PriceGroupState::levelCard).ifPresent(s -> store.save(shopId, s.levelCardSeen()));
    }

    // ---------- our team ----------

    @Transactional(readOnly = true)
    public WaitingNotes waitingNotes(UUID adminId, int page) {
        requireSuperAdmin(adminId);
        if (page < 1 || page > 1_000) {
            throw SalonCalendar.invalid("page", "must be from 1 to 1000");
        }
        List<WaitingNote> notes = store.openNotes((page - 1) * NOTES_PAGE, NOTES_PAGE).stream().map(n -> {
            Salon salon = store.salon(n.shopId()).orElseThrow(PriceGroupDesk::noSalon);
            return new WaitingNote(n.id(), n.shopId(), salon.name(), n.words(), n.at(), view(salon));
        }).toList();
        return new WaitingNotes(notes, store.openNotes());
    }

    @Transactional(readOnly = true)
    public TeamPriceGroup forTeam(UUID adminId, UUID shopId) {
        requireSuperAdmin(adminId);
        return teamView(shopId);
    }

    /**
     * A person of our team sets the group itself (null: none). It stays while the prices give what they give now; once they give
     * another one, the usual 30 days run. Kept with who, when and why; a waiting note of the owner's is answered by it.
     */
    @Transactional
    public TeamPriceGroup correct(UUID adminId, UUID shopId, PriceGroup to, String reasonInput) {
        requireSuperAdmin(adminId);
        OwnShop.refuse(memberships, adminId, shopId);
        String reason = clean(REASON, reasonInput);
        store.lock(shopId);
        Salon salon = store.salon(shopId).orElseThrow(PriceGroupDesk::noSalon);
        Instant now = now();
        PriceGroup says = PriceGroupRule.of(salon.kind(), store.prices(shopId), store.ranges(salon.cityId())).group();
        PriceGroupState had = store.state(shopId).orElseGet(() -> salon.live()
                ? PriceGroupState.first(says, salon.choseALevel(), now).state()
                : new PriceGroupState(says, PriceGroupState.NOT_LIVE, null, null, false, null, salon.choseALevel(), now));
        store.save(shopId, had.corrected(to, says, now));
        store.add(shopId, new Event("CORRECTED", had.group(), to, adminId, reason, now));
        boolean told = store.decideOpen(shopId, reason, adminId, now);
        boolean changed = !Objects.equals(had.group(), to);
        if (told || changed) {
            notices.groupSettled(shopId, changed, now);
        }
        return teamView(shopId);
    }

    /** "The group is right", with a reason the owner reads. 404 NOTE_NOT_FOUND; 409 NOTE_OVER: decided meanwhile. */
    @Transactional
    public void groupIsRight(UUID adminId, UUID noteId, String reason) {
        requireSuperAdmin(adminId);
        Note note = store.note(noteId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOTE_NOT_FOUND", "No such note."));
        OwnShop.refuse(memberships, adminId, note.shopId());
        Instant now = now();
        if (!store.decide(noteId, "RIGHT", clean(REASON, reason), adminId, now)) {
            throw new ApiException(HttpStatus.CONFLICT, "NOTE_OVER", "Someone else decided this.");
        }
        notices.groupSettled(note.shopId(), false, now);
    }

    // ---------- views ----------

    private PriceGroupView view(Salon salon) {
        Result result = PriceGroupRule.of(salon.kind(), store.prices(salon.id()), store.ranges(salon.cityId()));
        PriceGroupState state = store.state(salon.id()).orElse(null);
        Instant now = now();
        PriceGroup group = state != null && (salon.live() || state.agrees(result.group())) ? state.group() : result.group();
        List<CountedService> counted = result.counted().stream().map(c -> new CountedService(c.priced().serviceId(),
                c.priced().name(), c.priced().paise(), c.priced().from(), c.group(),
                new Ranges(c.range().midFromPaise(), c.range().higherFromPaise()))).toList();
        Next next = !salon.live() || state == null || !state.moving() ? null
                : new Next(state.next(), LocalDate.ofInstant(movesBy(state, now), SalonTime.ZONE));
        Instant corrects = salon.live() && state != null && now.isBefore(state.followsUntil()) ? state.followsUntil() : null;
        return new PriceGroupView(group, salon.live(), counted, next,
                result.missing().stream().map(CommonService::inOurList).toList(),
                result.from().stream().map(p -> new FromService(p.serviceId(), p.name(), p.paise())).toList(),
                group == null && counted.isEmpty() && result.from().isEmpty() && store.bridal(salon.id()), corrects,
                salon.live() && state != null && state.levelCard(),
                store.suggestions(salon.id(), HISTORY).stream().filter(Suggestion::open).map(s -> new PriceSuggestion(s.id(),
                        s.serviceId(), s.serviceName(), s.oldPaise(), s.newPaise())).toList(),
                store.lastNote(salon.id()).map(PriceGroupDesk::noteView).orElse(null));
    }

    /** The job's first round after the 30 days: the day the owner reads is the day it happens. */
    private static Instant movesBy(PriceGroupState state, Instant now) {
        Instant by = state.movesAt().plus(JOB_EVERY);
        return by.isBefore(now) ? now : by;
    }

    private static NoteView noteView(Note n) {
        return new NoteView(n.words(), n.at(), n.answer(), n.reason());
    }

    TeamPriceGroup teamView(UUID shopId) {
        Salon salon = store.salon(shopId).orElseThrow(PriceGroupDesk::noSalon);
        List<Event> events = store.events(shopId, HISTORY);
        List<Suggestion> asked = store.suggestions(shopId, HISTORY);
        Set<UUID> people = new HashSet<>();
        events.stream().map(Event::by).filter(Objects::nonNull).forEach(people::add);
        asked.stream().map(Suggestion::by).forEach(people::add);
        Map<UUID, Person> names = users.find(people);
        return new TeamPriceGroup(shopId, salon.name(), view(salon), events.stream().map(e -> new HistoryLine(e.kind(), e.from(),
                e.to(), name(names, e.by()), e.reason(), e.at())).toList(), asked.stream().map(s -> new AskedPrice(s.id(),
                s.serviceId(), s.serviceName(), s.oldPaise(), s.newPaise(), name(names, s.by()), s.at(),
                s.answer() != null || s.open() ? s.answer() : "OVER", s.answeredAt())).toList());
    }

    private static String name(Map<UUID, Person> names, UUID id) {
        return Optional.ofNullable(id == null ? null : names.get(id)).map(Person::name).orElse(null);
    }

    // ---------- who ----------

    /** The salon of its owner (403 OWNER_ONLY for the others who work there). */
    Salon salonOf(UUID userId) {
        Membership m = memberships.find(userId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NO_SHOP",
                "You haven't registered or joined a shop yet."));
        if (!"SALON".equals(m.shopType())) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_A_SALON", "This is only for salons.");
        }
        if (!"OWNER".equals(m.role())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can see this.");
        }
        return store.salon(m.shopId()).orElseThrow(PriceGroupDesk::noSalon);
    }

    void requireSuperAdmin(UUID userId) {
        TeamRole role = users.teamRole(userId);
        if (!role.onTeam()) {
            throw ApiException.notFound("Page");
        }
        if (role != TeamRole.SUPER_ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPER_ADMIN_ONLY", "Only a super admin can do this.");
        }
    }

    static ApiException noSalon() {
        return new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon.");
    }

    private Instant now() {
        return SalonPriceGroups.moment(clock);
    }
}

package in.apnidukan.leads.service;

import in.apnidukan.common.privacy.PrivacyVault;

import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.leads.repo.LeadStore;
import in.apnidukan.leads.repo.LeadStore.Lead;
import in.apnidukan.leads.repo.LeadStore.Salon;
import in.apnidukan.leads.repo.PincodeDirectory;
import in.apnidukan.leads.repo.PincodeDirectory.Pin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The admin website's Leads page, for the field team (field agents and super admins; 404 for anyone else, as for the
 * other field-team pages): districts and their areas (pincodes), a live scan of one area ({@link LeadScanner}), the
 * team's work on each lead, follow-ups due, and the funnel.
 *
 * <p>Who may change what: anyone on the field team may update any lead's status, note, follow-up and WhatsApp
 * consent (they work an area together). A field agent may take an unassigned lead or let go of their own; only a
 * super admin assigns a lead to someone else or takes it from them (403 ASSIGNED_TO_SOMEONE_ELSE).
 *
 * <p>What a field agent sees of a Clozest salon is its name and status (so nobody pitches a salon that's already on
 * Clozest); the salon's id, for opening its page, only goes to super admins (agents see only their assigned salons'
 * pages, as elsewhere). An owner's phone is used for matching and never sent.
 */
@Service
public class LeadService {

    private static final Logger log = LoggerFactory.getLogger(LeadService.class);

    public static final Set<String> STATUSES = Set.of("NEW", "NO_ANSWER", "CALLED", "VISITED", "INTERESTED",
            "NOT_INTERESTED");

    // ---- Answers ---------------------------------------------------------------------------------------------------

    public record PersonView(UUID id, String name) {
    }

    /**
     * A city or district the search found. {@code district} is its name (a city's too: "Hyderabad");
     * {@code districts}: a city's districts; {@code matched}: what matched when not its name ("Bangalore",
     * "500087 · JJ Nagar Colony", "Yapral (500087)"); {@code pincode}: the area to tick when it's picked.
     */
    public record DistrictView(PincodeDirectory.Kind kind, String district, String state, int pincodes,
                               List<String> districts, String matched, String pincode) {
        public DistrictView {
            districts = List.copyOf(districts);
        }
    }

    /**
     * One area. {@code mine}: the caller covers it as a field agent. {@code onMap}: India Post has a point for it (an
     * area without one may still be scannable: Mapbox may know it). The rest are counts of saved leads and of Clozest
     * salons there.
     */
    public record AreaView(String pincode, String places, String district, boolean mine, boolean onMap, int contacted,
                           int interested, int signedUp, int onClozest) {
    }

    public record AreasView(PincodeDirectory.Kind kind, String district, String state, List<String> districts,
                            List<AreaView> areas) {
        public AreasView {
            districts = List.copyOf(districts);
            areas = List.copyOf(areas);
        }
    }

    public record HoursView(int days, String opens, String closes, boolean late) {
    }

    /**
     * The team's work on a business.
     *
     * @param forgottenAt     when its details were forgotten (DPDP), null if they weren't
     * @param forgottenReason ASKED (the business asked: don't contact it, it can't be saved again) or INACTIVE (nobody
     *                        worked on it for a year: saving it again starts afresh); null if not forgotten
     */
    public record LeadView(String status, String note, PersonView assignedTo, LocalDate followUpOn,
                           boolean whatsappOk, Instant whatsappOkAt, PersonView whatsappOkBy, Instant signedUpAt,
                           PersonView creditedTo, int version, Instant updatedAt, PersonView updatedBy,
                           Instant forgottenAt, String forgottenReason) {
    }

    /** A Clozest salon. {@code shopId} only for super admins (see the class comment). */
    public record ClozestView(UUID shopId, String name, String status) {
    }

    /**
     * One business in an area.
     *
     * @param onMapbox  false for a lead the team contacted that Mapbox didn't list this time (its saved details shown)
     * @param kind      {@link PoiKinds.Kind}
     * @param priority  HIGH (75+), MEDIUM (50+) or LOW, from {@code score}
     * @param phone     10 digits when it is an Indian mobile number, else as Mapbox gives it; null if none
     * @param lead      the team's work on it, null if none yet
     * @param clozest   the Clozest salon it is, null if it isn't on Clozest
     * @param matchKey  proof that {@code phone} is this business's own (sent back on a refresh; {@link LeadMatchKeys}),
     *                  null without a mobile number
     */
    public record ShopView(String mapboxId, String name, String address, double latitude, double longitude,
                           String pincode, boolean onMapbox, String kind, boolean chain, int score, String priority,
                           String phone, String website, HoursView hours, LeadView lead, ClozestView clozest,
                           String matchKey) {
    }

    /** A Clozest salon in the area that no business found on the map matched (so "On Clozest" lists every salon). */
    public record SalonView(UUID shopId, String name, String status, double latitude, double longitude) {
    }

    public record UsageView(String month, long used, long cap) {
    }

    /**
     * One area's scan.
     *
     * @param partial some of the search didn't finish (Mapbox failed a request, the month's cap, or time): the list
     *                may miss businesses; scanning again later fills the gaps
     */
    public record ScanView(String pincode, String places, String district, String state, List<ShopView> shops,
                           List<SalonView> clozestOnly, int requests, boolean partial, boolean capReached,
                           UsageView usage, Instant asOf) {
        public ScanView {
            shops = List.copyOf(shops);
            clozestOnly = List.copyOf(clozestOnly);
        }
    }

    // ---- Keeping a searched area up to date (no map requests) -----------------------------------------------------

    /**
     * An area the page watches (a searched area, or the pincode of a business shown in one), and the {@code asOf} of
     * the last scan, refresh or check that brought it up to date.
     */
    public record AreaSince(String pincode, Instant since) {
    }

    public record ChangesRequest(List<AreaSince> areas) {
        public ChangesRequest {
            // A copy that keeps nulls: a null in the list is refused as 400 areas, not a 500
            areas = areas == null ? null : Collections.unmodifiableList(new ArrayList<>(areas));
        }
    }

    /** An area where something changed after its {@code since}: the time of the last change there. */
    public record ChangeView(String pincode, Instant changedAt) {
    }

    /**
     * Which areas changed. {@code asOf}: the {@code since} to send next time for every area not listed (a little
     * before now: a change being saved this moment is still found next time).
     */
    public record ChangesView(Instant asOf, List<ChangeView> areas) {
        public ChangesView {
            areas = List.copyOf(areas);
        }
    }

    /**
     * A business the page shows in the area (from its scan), to be matched against the Clozest salons again. Its
     * {@code phone} counts only with the {@code matchKey} the scan gave for it.
     */
    public record SeenShop(String mapboxId, String name, Double latitude, Double longitude, String phone,
                           String matchKey) {
    }

    public record RefreshRequest(List<SeenShop> shops) {
        public RefreshRequest {
            shops = shops == null ? null : Collections.unmodifiableList(new ArrayList<>(shops));
        }
    }

    /** One business as it is now: the team's work on it and the Clozest salon it is (each null if none). */
    public record ShopStatusView(String mapboxId, LeadView lead, ClozestView clozest) {
    }

    /**
     * An area's leads and Clozest salons as they are now, for the businesses the page sent ({@code shops}, in the order
     * sent), plus contacted leads there the page doesn't show yet ({@code saved}, as a scan lists them) and the salons no
     * business matched ({@code clozestOnly}). {@code asOf}: the area's next {@code since}.
     */
    public record AreaStatusView(String pincode, List<ShopStatusView> shops, List<ShopView> saved,
                                 List<SalonView> clozestOnly, Instant asOf) {
        public AreaStatusView {
            shops = List.copyOf(shops);
            saved = List.copyOf(saved);
            clozestOnly = List.copyOf(clozestOnly);
        }
    }

    /**
     * How far before now {@code asOf} is: a change stamped a while before it is committed (a save waiting for a lock,
     * the matching job's batch) or by a server whose clock is a little behind is still found next time. A change in
     * that window may be listed once more (one extra refresh).
     */
    static final Duration SETTLE = Duration.ofSeconds(30);
    /** At most this many areas a check (more than all of Hyderabad's 169). */
    static final int MAX_AREAS = 300;
    /** At most this many businesses a refresh (far more than a scan of one area finds). */
    static final int MAX_SEEN = 3000;

    public record EventView(Instant at, PersonView by, String field, String oldValue, String newValue) {
    }

    /**
     * A lead with a follow-up due: its saved details (name, phone and point only once contacted) and what the page needs
     * to change it from the list (the version, the WhatsApp consent).
     */
    /** @param updatedAt when it was last worked (My leads' order; with mapboxId, the next page's cursor) */
    public record DueView(String mapboxId, String name, String phone, Double latitude, Double longitude,
                          String pincode, String places, String status, LocalDate followUpOn, String note,
                          PersonView assignedTo, boolean whatsappOk, int version, Instant updatedAt) {
    }

    public record FunnelArea(String pincode, String places, int touched, int contacted, int interested,
                             int notInterested, int signedUp) {
    }

    public record FunnelPerson(PersonView person, int assigned, int contacted, int interested, int signedUp) {
    }

    public record FunnelView(PincodeDirectory.Kind kind, String district, String state, List<FunnelArea> areas,
                             List<FunnelPerson> people) {
        public FunnelView {
            areas = List.copyOf(areas);
            people = List.copyOf(people);
        }
    }

    /**
     * A change to a lead: the team's fields as the page now shows them, the business's details from the scan (kept
     * only once it's been contacted), and the version the page last saw (null for a lead not saved yet).
     */
    public record SaveLead(String status, String note, UUID assignedTo, LocalDate followUpOn, Boolean whatsappOk,
                           String pincode, String name, String phone, Double latitude, Double longitude,
                           Integer version) {
    }

    // ---- Wiring ----------------------------------------------------------------------------------------------------

    private final PincodeDirectory pincodes;
    private final LeadStore store;
    private final LeadScanner scanner;
    private final UserDirectory users;
    private final RateLimiter limits;
    private final LeadMatchKeys keys;
    private final Clock clock;
    private final PrivacyVault vault;
    private final int scansPerHour;
    private final int lookupsPerHour;
    private final int checksPerMinute;
    private final int refreshesPerMinute;

    public LeadService(PincodeDirectory pincodes, LeadStore store, LeadScanner scanner, UserDirectory users,
                       RateLimiter limits, LeadMatchKeys keys, Clock clock, PrivacyVault vault,
                       @Value("${app.leads.scans-per-hour:60}") int scansPerHour,
                       @Value("${app.leads.lookups-per-hour:30}") int lookupsPerHour,
                       @Value("${app.leads.checks-per-minute:6}") int checksPerMinute,
                       @Value("${app.leads.refreshes-per-minute:60}") int refreshesPerMinute) {
        this.pincodes = pincodes;
        this.store = store;
        this.scanner = scanner;
        this.users = users;
        this.limits = limits;
        this.keys = keys;
        this.clock = clock;
        this.vault = vault;
        this.scansPerHour = scansPerHour;
        this.lookupsPerHour = lookupsPerHour;
        this.checksPerMinute = checksPerMinute;
        this.refreshesPerMinute = refreshesPerMinute;
    }

    // ---- Districts and areas ---------------------------------------------------------------------------------------

    /**
     * Cities and districts for what was typed (2 to 60 characters; shorter answers an empty list), at most 15: by
     * name, another name, a pincode or a post office (see {@link PincodeDirectory#search}). Free: our own list.
     */
    public List<DistrictView> districts(UUID caller, String typed, boolean cities) {
        requireTeam(caller);
        if (typed == null || typed.strip().length() > 60) {
            throw invalid("q");
        }
        return pincodes.search(typed, 15, cities).stream().map(LeadService::view).toList();
    }

    /**
     * What people call a place ("Yapral", "HITEC City"), when our own list has no match: Mapbox's localities for it
     * (one map request, counted against the month's cap), each offered as the city or district its pincode is in, with
     * that area to tick. 3 to 60 characters with a letter (400 q). At most app.leads.lookups-per-hour (30) per person (429
     * TOO_MANY_REQUESTS); the scanner's MAPBOX_* answers. Nothing Mapbox answers is kept.
     */
    public List<DistrictView> places(UUID caller, String typed) {
        requireTeam(caller);
        String q = typed == null ? "" : typed.strip();
        if (q.length() < 3 || q.length() > 60 || q.chars().noneMatch(Character::isLetter)) {
            throw invalid("q");
        }
        String key = "lead-lookups:" + caller;
        try {
            if (!limits.tryHit(key, lookupsPerHour, Duration.ofHours(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "Too many place look-ups this hour. Wait a while and try again.")
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the look-up count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
        List<MapboxSearch.Locality> found;
        try {
            found = scanner.localities(q);
        } catch (ApiException refused) {
            // Not looked up (map off, cap, busy): it doesn't use the hourly allowance
            try {
                limits.giveBack(key);
            } catch (DataAccessException redisDown) {
                log.warn("Redis didn't take the look-up back ({})", redisDown.getClass().getSimpleName());
            }
            throw refused;
        }
        Map<String, DistrictView> out = new LinkedHashMap<>();
        for (MapboxSearch.Locality l : found) {
            pincodes.pin(l.pincode()).ifPresent(pin -> pincodes.placeOf(pin).ifPresent(place ->
                    out.putIfAbsent(pin.pincode(), view(new PincodeDirectory.Hit(place,
                            l.name() + " (" + pin.pincode() + ")", pin.pincode())))));
        }
        return List.copyOf(out.values());
    }

    private static DistrictView view(PincodeDirectory.Hit h) {
        PincodeDirectory.Place p = h.place();
        return new DistrictView(p.kind(), p.name(), p.state(), p.pins().size(), p.districts(), h.matched(),
                h.pincode());
    }

    /**
     * A city's or district's areas with each area's counts: a district's in pincode order; a city's district by
     * district, its own first. 404 DISTRICT_NOT_FOUND.
     */
    @Transactional(readOnly = true)
    public AreasView areas(UUID caller, String kind, String district, String state) {
        requireTeam(caller);
        PincodeDirectory.Place d = place(kind, district, state);
        Set<String> mine = new HashSet<>(store.coveredBy(caller));
        List<String> codes = d.pins().stream().map(Pin::pincode).toList();
        Map<String, LeadStore.AreaCount> counts = store.areaCounts(codes);
        List<AreaView> areas = new ArrayList<>();
        for (Pin p : d.pins()) {
            LeadStore.AreaCount c = counts.get(p.pincode());
            areas.add(new AreaView(p.pincode(), p.places(), p.district(), mine.contains(p.pincode()),
                    p.latitude() != null, c == null ? 0 : c.contacted(), c == null ? 0 : c.interested(),
                    c == null ? 0 : c.signedUp(), c == null ? 0 : c.salons()));
        }
        return new AreasView(d.kind(), d.name(), d.state(), d.districts(), areas);
    }

    /** A city or district (kind CITY or DISTRICT, the default): 400 kind for anything else, 404 DISTRICT_NOT_FOUND. */
    private PincodeDirectory.Place place(String kind, String name, String state) {
        PincodeDirectory.Kind k;
        try {
            k = kind == null || kind.isBlank() ? PincodeDirectory.Kind.DISTRICT
                    : PincodeDirectory.Kind.valueOf(kind.strip());
        } catch (IllegalArgumentException e) {
            throw invalid("kind");
        }
        return pincodes.place(k, text(name), text(state))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "DISTRICT_NOT_FOUND",
                        "That city or district isn't in the list."));
    }

    // ---- Scanning --------------------------------------------------------------------------------------------------

    /**
     * Searches one area live (see {@link LeadScanner}) and joins in the team's leads and the Clozest salons there.
     * 404 AREA_NOT_FOUND for a pincode not in India Post's list; 429 TOO_MANY_REQUESTS past app.leads.scans-per-hour
     * scans by one person; the scanner's own answers (MAPBOX_OFF, SCAN_BUSY, MAPBOX_CAP_REACHED, AREA_NOT_ON_MAP,
     * MAPBOX_REFUSED). Contacted leads Mapbox didn't list are shown from their saved details; a business that turns
     * out to be a Clozest salon now gets its lead tied to that salon (signed up).
     */
    public ScanView scan(UUID caller, String pincode) {
        TeamRole role = requireTeam(caller);
        Pin pin = pincodes.pin(text(pincode)).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "AREA_NOT_FOUND", "That pincode isn't in the list."));
        requireScansLeft(caller);
        LeadScanner.Found found;
        try {
            found = scanner.scan(pin);
        } catch (ApiException refused) {
            // Refused before searching (busy, cap, not set up, not on the map): it doesn't use the hourly allowance
            giveBackScan(caller);
            throw refused;
        }

        Instant asOf = clock.instant().minus(SETTLE);
        List<Poi> pois = found.pois();
        List<ClozestMatch.Candidate> seen = new ArrayList<>();
        for (Poi p : pois) {
            seen.add(new ClozestMatch.Candidate(p.mapboxId(), p.name(), p.latitude(), p.longitude(), p.phone()));
        }
        Joined j = join(pin.pincode(), seen, true);
        Map<UUID, PersonView> people = people(j.leads().values());
        boolean admin = role == TeamRole.SUPER_ADMIN;

        List<ShopView> shops = new ArrayList<>();
        for (Poi p : pois) {
            shops.add(shop(p, j.leads().get(p.mapboxId()), j.matched().get(p.mapboxId()), people, admin,
                    pin.pincode()));
        }
        shops.addAll(savedShops(j, people, admin));
        shops.sort(Comparator.comparingInt(ShopView::score).reversed().thenComparing(ShopView::name));
        return new ScanView(pin.pincode(), pin.places(), pin.district(), pin.state(), shops, clozestOnly(j, admin),
                found.requests(), found.partial(), found.capReached(), usageView(), asOf);
    }

    /**
     * An area's leads and salons joined to the businesses shown there. {@code leads}: the saved leads among them and
     * the contacted leads of the area (as they are after linking); {@code saved}: those contacted leads that aren't
     * among the businesses shown; {@code matched}: the salon each business or saved lead is.
     */
    private record Joined(Map<String, Lead> leads, List<Lead> saved, List<Salon> salons, Map<String, Salon> matched) {
    }

    /**
     * Joins the area's leads and Clozest salons to the businesses shown ({@code seen}): a lead already tied to a salon
     * keeps that salon, the rest are matched ({@link ClozestMatch}) against the salons still free. With {@code link},
     * contacted leads matched for the first time are tied to their salon (only from Mapbox's own details: a scan).
     */
    private Joined join(String pincode, List<ClozestMatch.Candidate> seen, boolean link) {
        Map<String, Lead> leads = store.leads(seen.stream().map(ClozestMatch.Candidate::id).toList());
        List<Lead> saved = store.contactedIn(List.of(pincode)).stream()
                .filter(l -> !leads.containsKey(l.mapboxId()))
                .toList();
        List<Salon> salons = store.salonsIn(List.of(pincode));

        List<ClozestMatch.Candidate> candidates = new ArrayList<>(seen);
        for (Lead l : saved) {
            if (l.latitude() != null) {
                candidates.add(new ClozestMatch.Candidate(l.mapboxId(), l.name(), l.latitude(), l.longitude(),
                        l.phone()));
            }
        }
        Map<UUID, Salon> byId = new HashMap<>();
        salons.forEach(s -> byId.put(s.shopId(), s));
        Map<String, Salon> matched = new HashMap<>();
        Set<UUID> tied = new HashSet<>();
        for (Lead l : concat(leads.values(), saved)) {
            if (l.shopId() != null && byId.containsKey(l.shopId())) {
                matched.put(l.mapboxId(), byId.get(l.shopId()));
                tied.add(l.shopId());
            }
        }
        List<Salon> free = salons.stream().filter(s -> !tied.contains(s.shopId())).toList();
        List<ClozestMatch.Candidate> open = candidates.stream().filter(c -> !matched.containsKey(c.id())).toList();
        ClozestMatch.match(open, free).forEach(matched::put);
        Map<String, Lead> all;
        if (link) {
            linkContacted(concat(leads.values(), saved), matched);
            all = refreshed(leads, saved, matched);
        } else {
            all = new LinkedHashMap<>(leads);
            saved.forEach(l -> all.put(l.mapboxId(), l));
        }
        return new Joined(all, saved, salons, matched);
    }

    /** The contacted leads Mapbox didn't list, shown from their saved details. */
    private List<ShopView> savedShops(Joined j, Map<UUID, PersonView> people, boolean admin) {
        List<ShopView> out = new ArrayList<>();
        for (Lead l : j.saved()) {
            out.add(savedShop(j.leads().getOrDefault(l.mapboxId(), l), j.matched().get(l.mapboxId()), people, admin));
        }
        return out;
    }

    /** The area's Clozest salons no business matched (so "On Clozest" lists every salon). */
    private static List<SalonView> clozestOnly(Joined j, boolean admin) {
        Set<UUID> shown = new HashSet<>();
        j.matched().values().forEach(s -> shown.add(s.shopId()));
        return j.salons().stream()
                .filter(s -> !shown.contains(s.shopId()))
                .map(s -> new SalonView(admin ? s.shopId() : null, s.name(), s.status(), s.latitude(), s.longitude()))
                .toList();
    }

    // ---- Keeping a searched area up to date ------------------------------------------------------------------------

    /**
     * Which of the page's areas changed since the page last brought each up to date (a lead saved or signed up, a
     * Clozest salon registered or changed status): the page then refreshes those ({@link #refresh}). Our own database
     * only: no map requests. At most {@link #MAX_AREAS} areas, each a pincode with a time (400 areas); a pincode no
     * longer in the list (the list was updated) is just never listed, so one old area can't stop the others; a time in
     * the future counts as now. At most app.leads.checks-per-minute (6) per person (429 TOO_MANY_REQUESTS; the page
     * checks every 30 seconds and just skips one); if Redis doesn't answer, the check goes ahead (it costs nothing).
     * Not in a transaction: one query, and a slow Redis never holds a database connection.
     */
    public ChangesView changes(UUID caller, ChangesRequest body) {
        requireTeam(caller);
        List<AreaSince> areas = body == null ? null : body.areas();
        if (areas == null || areas.size() > MAX_AREAS) {
            throw invalid("areas");
        }
        Instant now = clock.instant();
        Map<String, Instant> since = new LinkedHashMap<>();
        for (AreaSince a : areas) {
            String pin = a == null ? null : text(a.pincode());
            if (pin == null || pin.length() > 6 || a.since() == null) {
                throw invalid("areas");
            }
            if (pincodes.pin(pin).isPresent()) {
                Instant at = a.since().isAfter(now) ? now : a.since();
                since.merge(pin, at, (x, y) -> x.isBefore(y) ? x : y);
            }
        }
        Instant asOf = now.minus(SETTLE);
        if (since.isEmpty()) {
            return new ChangesView(asOf, List.of());
        }
        requireWithin("lead-checks:" + caller, checksPerMinute, "Checking for changes too often. It goes on shortly.");
        List<ChangeView> changed = store.changedSince(since).entrySet().stream()
                .map(e -> new ChangeView(e.getKey(), e.getValue()))
                .toList();
        return new ChangesView(asOf, changed);
    }

    /**
     * One area's leads and Clozest salons as they are now, for the businesses the page shows there ({@code shops},
     * from its scan): matched against the salons as a scan matches them, from our own database only (no map requests).
     * The details sent come from the page, so nothing is saved: a lead is tied to the salon it became only by a scan
     * or the matching job ({@link LeadMatchJob}). A phone counts only as the lead's saved phone or with the scan's
     * {@code matchKey} for it ({@link LeadMatchKeys}): made-up numbers never match. 404 AREA_NOT_FOUND; 400 shops
     * (more than {@link #MAX_SEEN}, or a business without an id or with one over 200 characters, a name over 300, or
     * half a point or one outside India). At most app.leads.refreshes-per-minute (60) per person (429
     * TOO_MANY_REQUESTS); if Redis doesn't answer, it goes ahead. Not in a transaction (read-only, like a scan's
     * reads), so a slow Redis never holds a database connection.
     */
    public AreaStatusView refresh(UUID caller, String pincode, RefreshRequest body) {
        TeamRole role = requireTeam(caller);
        Pin pin = pincodes.pin(text(pincode)).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "AREA_NOT_FOUND", "That pincode isn't in the list."));
        List<SeenShop> sent = body == null ? null : body.shops();
        if (sent == null || sent.size() > MAX_SEEN) {
            throw invalid("shops");
        }
        Map<String, SeenShop> seen = new LinkedHashMap<>();
        for (SeenShop s : sent) {
            String id = s == null ? null : text(s.mapboxId());
            if (id == null || id.length() > 200 || (s.name() != null && s.name().length() > 300)
                    || (s.latitude() == null) != (s.longitude() == null)
                    || (s.latitude() != null && (s.latitude() < 6 || s.latitude() > 37.6 || s.longitude() < 68
                    || s.longitude() > 97.5))) {
                throw invalid("shops");
            }
            seen.putIfAbsent(id, s);
        }
        requireWithin("lead-refreshes:" + caller, refreshesPerMinute,
                "Too many areas brought up to date this minute. It goes on shortly.");
        Instant asOf = clock.instant().minus(SETTLE);
        Map<String, Lead> known = store.leads(seen.keySet());
        List<ClozestMatch.Candidate> candidates = new ArrayList<>();
        seen.forEach((id, s) -> {
            Lead l = known.get(id);
            String sent10 = ClozestMatch.phone10(s.phone());
            // The lead's saved phone, else the map's own phone for it (with its key); never a made-up number
            String phone = l != null && l.phone() != null ? l.phone()
                    : sent10 != null && keys.valid(id, sent10, s.matchKey()) ? sent10 : null;
            // Without a point only the phone can match (a point far from any salon)
            candidates.add(new ClozestMatch.Candidate(id, s.name() == null ? "" : s.name(),
                    s.latitude() == null ? 0 : s.latitude(), s.longitude() == null ? 0 : s.longitude(), phone));
        });
        Joined j = join(pin.pincode(), candidates, false);
        Map<UUID, PersonView> people = people(j.leads().values());
        boolean admin = role == TeamRole.SUPER_ADMIN;
        List<ShopStatusView> shops = new ArrayList<>();
        for (String id : seen.keySet()) {
            Lead l = j.leads().get(id);
            shops.add(new ShopStatusView(id, l == null ? null : leadView(l, people), clozest(j.matched().get(id), admin)));
        }
        return new AreaStatusView(pin.pincode(), shops, savedShops(j, people, admin), clozestOnly(j, admin), asOf);
    }

    /**
     * 429 TOO_MANY_REQUESTS (with Retry-After) past {@code max} in a minute for this key. These read only our own
     * database, so if Redis doesn't answer they go ahead.
     */
    private void requireWithin(String key, int max, String message) {
        try {
            if (!limits.tryHit(key, max, Duration.ofMinutes(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", message)
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the count for {} ({}); letting it through", key.substring(0, key.indexOf(':')),
                    redisDown.getClass().getSimpleName());
        }
    }

    /** Contacted leads matched to a salon for the first time are tied to it (once; LeadStore.link has the rules). */
    private void linkContacted(Collection<Lead> all, Map<String, Salon> matched) {
        Instant now = clock.instant();
        for (Lead l : all) {
            Salon s = matched.get(l.mapboxId());
            // A business that asked to be forgotten is never tied to a salon (nobody works on it again)
            if (s != null && l.shopId() == null && !"NEW".equals(l.status()) && l.forgottenAt() == null
                    && store.link(l.mapboxId(), s.shopId(), now)) {
                store.event(l.mapboxId(), null, "SIGNED_UP", null, s.name(), now);
            }
        }
    }

    /** The leads again where linking changed them (so the page shows "signed up" and the new version). */
    private Map<String, Lead> refreshed(Map<String, Lead> leads, List<Lead> saved, Map<String, Salon> matched) {
        Map<String, Lead> all = new LinkedHashMap<>(leads);
        saved.forEach(l -> all.put(l.mapboxId(), l));
        List<String> changed = all.values().stream()
                .filter(l -> l.shopId() == null && !"NEW".equals(l.status()) && matched.containsKey(l.mapboxId()))
                .map(Lead::mapboxId)
                .toList();
        if (!changed.isEmpty()) {
            all.putAll(store.leads(changed));
        }
        return all;
    }

    private ShopView shop(Poi p, Lead lead, Salon salon, Map<UUID, PersonView> people, boolean admin,
                          String pincode) {
        int score = PoiKinds.score(p);
        String phone = ClozestMatch.phone10(p.phone());
        Poi.Hours h = p.hours();
        return new ShopView(p.mapboxId(), p.name(), p.address(), p.latitude(), p.longitude(),
                p.postcode() == null ? pincode : p.postcode(), true, PoiKinds.kind(p).name(), PoiKinds.chain(p),
                score, priority(score), phone != null ? phone : p.phone(), p.website(),
                h == null ? null : new HoursView(h.days(), h.opens(), h.closes(), h.late()),
                lead == null ? null : leadView(lead, people), clozest(salon, admin), keys.of(p.mapboxId(), phone));
    }

    private ShopView savedShop(Lead l, Salon salon, Map<UUID, PersonView> people, boolean admin) {
        Poi p = new Poi(l.mapboxId(), l.name() == null ? "" : l.name(), null,
                l.latitude() == null ? 0 : l.latitude(), l.longitude() == null ? 0 : l.longitude(), l.pincode(),
                List.of(), l.phone(), null, null);
        int score = PoiKinds.score(p);
        return new ShopView(l.mapboxId(), p.name(), null, p.latitude(), p.longitude(), l.pincode(), false,
                PoiKinds.kind(p).name(), PoiKinds.chain(p), score, priority(score), l.phone(), null, null,
                leadView(l, people), clozest(salon, admin), keys.of(l.mapboxId(), l.phone()));
    }

    private static ClozestView clozest(Salon s, boolean admin) {
        return s == null ? null : new ClozestView(admin ? s.shopId() : null, s.name(), s.status());
    }

    static String priority(int score) {
        return score >= 75 ? "HIGH" : score >= 50 ? "MEDIUM" : "LOW";
    }

    // ---- Saving a lead ---------------------------------------------------------------------------------------------

    /**
     * Saves the team's work on a lead (see {@link SaveLead}). 400 VALIDATION_FAILED names the field: status (also a
     * lead someone tried to reach going back to NEW: its saved record would be lost), note (500 at most), followUpOn
     * (a new date not before today, at most a year ahead; an unchanged past date is fine), pincode, name (needed, 150
     * at most, once tried), phone, latitude/longitude, whatsappOk (only once someone spoke to the owner, and only with
     * a mobile number), assignedTo (a new assignee not on the field team). 403 ASSIGNED_TO_SOMEONE_ELSE (see the class
     * comment). 409 LEAD_SIGNED_UP: a lead that became a Clozest salon keeps its status. 409 LEAD_CHANGED when someone
     * saved it since the page loaded it (details: the lead now). A save that changes nothing answers the lead as it is.
     *
     * <p>Saving never ties a lead to a salon: the details here come from the page, so a lead becomes "signed up" only
     * from Mapbox's own details in a scan, or from the matching job ({@link LeadMatchJob}), and only for a salon that
     * registered after the team first tried to reach it.
     */
    @Transactional
    public LeadView save(UUID caller, String mapboxId, SaveLead body) {
        TeamRole role = requireTeam(caller);
        if (mapboxId == null || mapboxId.isBlank() || mapboxId.length() > 200) {
            throw ApiException.notFound("Lead");
        }
        if (body == null) {
            throw invalid("status");
        }
        Instant now = clock.instant();
        LocalDate today = now.atZone(LeadScanner.INDIA).toLocalDate();
        String status = body.status() == null ? "NEW" : body.status();
        if (!STATUSES.contains(status)) {
            throw invalid("status");
        }
        String note = body.note() == null ? "" : body.note().strip();
        if (note.length() > 500) {
            throw invalid("note");
        }
        String pincode = text(body.pincode());
        if (pincode == null || pincodes.pin(pincode).isEmpty()) {
            throw invalid("pincode");
        }
        boolean tried = !"NEW".equals(status);
        String name = text(body.name());
        String phone = body.phone() == null || body.phone().isBlank() ? null : ClozestMatch.phone10(body.phone());
        if (tried && (name == null || name.length() > 150)) {
            throw invalid("name");
        }
        if (body.phone() != null && !body.phone().isBlank() && phone == null) {
            throw invalid("phone");
        }
        Double lat = round6(body.latitude());
        Double lng = round6(body.longitude());
        if ((lat == null) != (lng == null) || (lat != null && (lat < 6 || lat > 37.6 || lng < 68 || lng > 97.5))) {
            throw invalid("latitude");
        }
        boolean whatsappOk = Boolean.TRUE.equals(body.whatsappOk());
        if (whatsappOk && (!SPOKEN.contains(status) || phone == null)) {
            throw invalid("whatsappOk");
        }

        Lead before = store.lock(mapboxId).orElse(null);
        // Saved on old data comes first: the other checks below compare with what was saved meanwhile
        if (before == null ? body.version() != null : !Objects.equals(body.version(), before.version())) {
            throw changed(before);
        }
        if (before != null && FORGOTTEN_ASKED.equals(before.forgottenReason())) {
            throw forgottenAsked();
        }
        LocalDate followUp = body.followUpOn();
        boolean newDate = followUp != null && !followUp.equals(before == null ? null : before.followUpOn());
        if (newDate && (followUp.isBefore(today) || followUp.isAfter(today.plusYears(1)))) {
            throw invalid("followUpOn");
        }
        UUID assignee = body.assignedTo();
        UUID current = before == null ? null : before.assignedTo();
        if (assignee != null && !assignee.equals(current) && !users.teamRole(assignee).onTeam()) {
            throw invalid("assignedTo");
        }
        if (before != null && !"NEW".equals(before.status()) && !tried) {
            throw invalid("status");
        }
        if (before != null && before.shopId() != null && !before.status().equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "LEAD_SIGNED_UP",
                    "This business has signed up on Clozest: its status stays as it was.");
        }
        if (role != TeamRole.SUPER_ADMIN && !Objects.equals(assignee, current)) {
            // A lead given to someone who has left the field team counts as free
            boolean free = current == null || !users.teamRole(current).onTeam();
            boolean takesFree = free && caller.equals(assignee);
            boolean letsGoOwn = caller.equals(current) && assignee == null;
            if (!takesFree && !letsGoOwn) {
                throw new ApiException(HttpStatus.FORBIDDEN, "ASSIGNED_TO_SOMEONE_ELSE",
                        "Only a super admin can give this lead to someone else.");
            }
        }
        boolean wasOk = before != null && before.whatsappOk();
        // Consent is for one number: with a new (or no) phone the old consent ends; someone asks the owner again and
        // ticks it on a later save
        if (wasOk && !Objects.equals(before.phone(), phone)) {
            whatsappOk = false;
        }
        boolean keepConsent = wasOk && whatsappOk;
        Lead after = new Lead(mapboxId, pincode, status, tried ? name : null, tried ? phone : null,
                tried ? lat : null, tried ? lng : null, note, assignee, followUp,
                tried ? (before != null && before.contactedAt() != null ? before.contactedAt() : now) : null,
                whatsappOk, whatsappOk ? (keepConsent ? before.whatsappOkAt() : now) : null,
                whatsappOk ? (keepConsent ? before.whatsappOkBy() : caller) : null,
                before == null ? null : before.shopId(), before == null ? null : before.signedUpAt(),
                before == null ? null : before.creditedTo(), before == null ? 0 : before.version(), now, caller,
                null, null);   // a lead forgotten for inactivity starts afresh when someone works on it again
        if (before != null && before.forgottenAt() == null && sameWork(before, after)) {
            return leadView(before, people(List.of(before)));
        }
        if (before == null) {
            if (!store.insert(after, now)) {
                throw changed(store.lock(mapboxId).orElse(null));
            }
        } else {
            store.update(after, now);
        }
        events(mapboxId, caller, before, after, now);
        Lead saved = store.lock(mapboxId).orElseThrow();
        return leadView(saved, people(List.of(saved)));
    }

    /** A business that asked us to forget its details. */
    static final String FORGOTTEN_ASKED = "ASKED";
    /** A lead nobody worked on for a year (LeadInactivityJob). */
    static final String FORGOTTEN_INACTIVE = "INACTIVE";

    /** What saving or forgetting again a business that asked to be forgotten answers. */
    private static ApiException forgottenAsked() {
        return new ApiException(HttpStatus.CONFLICT, "LEAD_FORGOTTEN",
                "This business asked us to forget its details. Don't contact it.");
    }

    /**
     * The business asked us to forget its details (DPDP: the owner withdrew consent, or asked for erasure): anyone on
     * the field team records it. Its name, phone, point, note, call-back, assignment and WhatsApp consent, and the
     * notes and numbers in its history, go into the locked copy (a year, then erased) and out of the lead; the lead
     * stays as a "don't contact" mark (saving it again answers 409 LEAD_FORGOTTEN), so nobody finds and calls it again
     * as new. A business never saved is marked too (its pincode from the scan). {@code version}: the lead's version the
     * page showed (null for one never saved); 409 LEAD_CHANGED when it changed meanwhile, 409 LEAD_FORGOTTEN when it
     * was forgotten already.
     */
    @Transactional
    public LeadView forget(UUID caller, String mapboxId, Integer version, String pincode) {
        requireTeam(caller);
        if (mapboxId == null || mapboxId.isBlank() || mapboxId.length() > 200) {
            throw ApiException.notFound("Lead");
        }
        Instant now = clock.instant();
        Lead before = store.lock(mapboxId).orElse(null);
        if (before == null ? version != null : !Objects.equals(version, before.version())) {
            throw changed(before);
        }
        if (before != null && FORGOTTEN_ASKED.equals(before.forgottenReason())) {
            throw forgottenAsked();
        }
        if (before == null) {
            String pin = text(pincode);
            if (pin == null || pincodes.pin(pin).isEmpty()) {
                throw invalid("pincode");
            }
            if (!store.insertForgotten(mapboxId, pin, caller, now)) {
                throw changed(store.lock(mapboxId).orElse(null));
            }
        } else {
            // Cleared after a year already (INACTIVE): its details are in the locked copy made then
            if (before.forgottenAt() == null) {
                keepLocked(before, FORGOTTEN_ASKED, now);
            }
            store.forget(mapboxId, FORGOTTEN_ASKED, caller, now);
        }
        store.event(mapboxId, caller, "FORGOTTEN", null, FORGOTTEN_ASKED, now);
        Lead saved = store.lock(mapboxId).orElseThrow();
        return leadView(saved, people(List.of(saved)));
    }

    /**
     * Forgets up to {@code max} contacted leads nobody worked on since {@code before} (LeadInactivityJob, in its
     * transaction): what was kept about each goes into the locked copy first. Returns how many.
     */
    @Transactional
    public int forgetInactive(Instant before, int max) {
        Instant now = clock.instant();
        List<Lead> due = store.inactive(before, max);
        for (Lead l : due) {
            keepLocked(l, FORGOTTEN_INACTIVE, now);
            store.forget(l.mapboxId(), FORGOTTEN_INACTIVE, null, now);
            store.event(l.mapboxId(), null, "FORGOTTEN", null, FORGOTTEN_INACTIVE, now);
        }
        return due.size();
    }

    /** The lead's personal details, and those in its history, into the locked copy (PrivacyVault). */
    private void keepLocked(Lead l, String reason, Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pincode", l.pincode());
        data.put("status", l.status());
        data.put("name", l.name());
        data.put("phone", l.phone());
        data.put("latitude", l.latitude());
        data.put("longitude", l.longitude());
        data.put("note", l.note());
        data.put("followUpOn", l.followUpOn() == null ? null : l.followUpOn().toString());
        data.put("assignedTo", str(l.assignedTo()));
        data.put("whatsappOk", l.whatsappOk());
        data.put("whatsappOkAt", l.whatsappOkAt() == null ? null : l.whatsappOkAt().toString());
        data.put("whatsappOkBy", str(l.whatsappOkBy()));
        List<Map<String, Object>> history = new ArrayList<>();
        for (LeadStore.Event e : store.personalEvents(l.mapboxId())) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("at", e.at().toString());
            row.put("by", str(e.byUser()));
            row.put("field", e.field());
            row.put("old", e.oldValue());
            row.put("new", e.newValue());
            history.add(row);
        }
        data.put("history", history);
        vault.keep(PrivacyVault.Subject.LEAD, l.mapboxId(), "LEAD_FORGOTTEN_" + reason, data, now);
    }

    /** Statuses where someone spoke to the owner (WhatsApp consent can be recorded). */
    static final Set<String> SPOKEN = Set.of("CALLED", "VISITED", "INTERESTED", "NOT_INTERESTED");

    private static Double round6(Double d) {
        return d == null ? null : Math.round(d * 1_000_000d) / 1_000_000d;
    }

    private static boolean sameWork(Lead a, Lead b) {
        return a.pincode().equals(b.pincode()) && a.status().equals(b.status()) && Objects.equals(a.name(), b.name())
                && Objects.equals(a.phone(), b.phone()) && Objects.equals(a.latitude(), b.latitude())
                && Objects.equals(a.longitude(), b.longitude()) && a.note().equals(b.note())
                && Objects.equals(a.assignedTo(), b.assignedTo()) && Objects.equals(a.followUpOn(), b.followUpOn())
                && a.whatsappOk() == b.whatsappOk() && Objects.equals(a.whatsappOkAt(), b.whatsappOkAt());
    }

    private void events(String id, UUID by, Lead before, Lead after, Instant now) {
        if (before == null || !before.status().equals(after.status())) {
            store.event(id, by, "STATUS", before == null ? null : before.status(), after.status(), now);
        }
        if (!(before == null ? "" : before.note()).equals(after.note())) {
            store.event(id, by, "NOTE", before == null ? null : before.note(), after.note(), now);
        }
        if (!Objects.equals(before == null ? null : before.assignedTo(), after.assignedTo())) {
            store.event(id, by, "ASSIGNED", str(before == null ? null : before.assignedTo()), str(after.assignedTo()), now);
        }
        if (!Objects.equals(before == null ? null : before.followUpOn(), after.followUpOn())) {
            store.event(id, by, "FOLLOW_UP", str(before == null ? null : before.followUpOn()), str(after.followUpOn()), now);
        }
        if (before != null && before.phone() != null && !before.phone().equals(after.phone())) {
            store.event(id, by, "PHONE", before.phone(), after.phone(), now);
        }
        if ((before != null && before.whatsappOk()) != after.whatsappOk()) {
            store.event(id, by, "WHATSAPP", String.valueOf(before != null && before.whatsappOk()),
                    String.valueOf(after.whatsappOk()), now);
        }
    }

    /** A lead's history, newest first (at most 50; none for a lead never saved). */
    @Transactional(readOnly = true)
    public List<EventView> history(UUID caller, String mapboxId) {
        return history(caller, mapboxId, 0);
    }

    /** Changes per page of a lead's history. */
    static final int HISTORY_PAGE = 50;

    /** A lead's history, newest first, 50 a page from {@code page} 0 (a shorter page is the last). */
    @Transactional(readOnly = true)
    public List<EventView> history(UUID caller, String mapboxId, int page) {
        requireTeam(caller);
        if (page < 0 || page > 1_000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("page", "not valid"));
        }
        List<LeadStore.Event> events = store.events(mapboxId, page * HISTORY_PAGE, HISTORY_PAGE);
        Set<UUID> ids = new HashSet<>();
        for (LeadStore.Event e : events) {
            ids.add(e.byUser());
            if ("ASSIGNED".equals(e.field())) {
                ids.add(uuid(e.oldValue()));
                ids.add(uuid(e.newValue()));
            }
        }
        Map<UUID, PersonView> people = names(ids);
        return events.stream().map(e -> {
            String o = e.oldValue();
            String n = e.newValue();
            if ("ASSIGNED".equals(e.field())) {
                o = nameOf(people, uuid(o));
                n = nameOf(people, uuid(n));
            }
            return new EventView(e.at(), e.byUser() == null ? null : people.get(e.byUser()), e.field(), o, n);
        }).toList();
    }

    // ---- Follow-ups, the funnel, usage -----------------------------------------------------------------------------

    /**
     * Follow-ups due today or earlier and not signed up yet, soonest first (at most 200): the caller's own; a super
     * admin may ask for everyone's ({@code everyone}; a field agent asking gets 403 SUPER_ADMIN_ONLY).
     */
    @Transactional(readOnly = true)
    public List<DueView> due(UUID caller, boolean everyone) {
        return due(caller, everyone, null, null);
    }

    /** Follow-ups per page (and My leads per page: MINE_PAGE). */
    static final int DUE_PAGE = 200;
    static final int MINE_PAGE = 300;

    /** due() one page at a time: after the previous page's last followUpOn and mapboxId (both or neither). */
    @Transactional(readOnly = true)
    public List<DueView> due(UUID caller, boolean everyone, LocalDate afterDate, String afterId) {
        TeamRole role = requireTeam(caller);
        if ((afterDate == null) != (afterId == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("afterId", "send afterDate and afterId together"));
        }
        if (everyone && role != TeamRole.SUPER_ADMIN) {
            throw superAdminOnly();
        }
        LocalDate today = clock.instant().atZone(LeadScanner.INDIA).toLocalDate();
        List<Lead> due = store.due(everyone ? null : caller, today, afterDate, afterId, DUE_PAGE);
        Map<UUID, PersonView> people = people(due);
        return due.stream().map(l -> dueView(l, people)).toList();
    }

    /**
     * My leads: the leads given to the caller that someone tried to reach and that haven't signed up, most recently
     * worked first (at most 300), from their saved details: no map search needed. A super admin may ask for everyone's
     * ({@code everyone}; a field agent asking gets 403 SUPER_ADMIN_ONLY).
     */
    @Transactional(readOnly = true)
    public List<DueView> mine(UUID caller, boolean everyone) {
        return mine(caller, everyone, null, null);
    }

    /** mine() one page at a time: after the previous page's last updatedAt and mapboxId (both or neither). */
    @Transactional(readOnly = true)
    public List<DueView> mine(UUID caller, boolean everyone, Instant afterUpdatedAt, String afterId) {
        TeamRole role = requireTeam(caller);
        if ((afterUpdatedAt == null) != (afterId == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("afterId", "send afterUpdatedAt and afterId together"));
        }
        if (everyone && role != TeamRole.SUPER_ADMIN) {
            throw superAdminOnly();
        }
        List<Lead> leads = store.worked(everyone ? null : caller, afterUpdatedAt, afterId, MINE_PAGE);
        Map<UUID, PersonView> people = people(leads);
        return leads.stream().map(l -> dueView(l, people)).toList();
    }

    private DueView dueView(Lead l, Map<UUID, PersonView> people) {
        return new DueView(l.mapboxId(), l.name(), l.phone(), l.latitude(), l.longitude(), l.pincode(),
                pincodes.pin(l.pincode()).map(Pin::places).orElse(l.pincode()), l.status(), l.followUpOn(), l.note(),
                person(people, l.assignedTo()), l.whatsappOk(), l.version(), l.updatedAt());
    }

    /** A district's funnel per area and per person (super admins only: 403 SUPER_ADMIN_ONLY). */
    @Transactional(readOnly = true)
    public FunnelView funnel(UUID caller, String kind, String district, String state) {
        if (requireTeam(caller) != TeamRole.SUPER_ADMIN) {
            throw superAdminOnly();
        }
        PincodeDirectory.Place d = place(kind, district, state);
        List<String> codes = d.pins().stream().map(Pin::pincode).toList();
        Map<String, String> places = new HashMap<>();
        d.pins().forEach(p -> places.put(p.pincode(), p.places()));
        List<FunnelArea> areas = store.funnel(codes).stream()
                .map(f -> new FunnelArea(f.pincode(), places.get(f.pincode()), f.touched(), f.contacted(),
                        f.interested(), f.notInterested(), f.signedUp()))
                .toList();
        List<LeadStore.PersonFunnel> rows = store.people(codes);
        Map<UUID, PersonView> names = names(rows.stream().map(LeadStore.PersonFunnel::userId).toList());
        List<FunnelPerson> people = rows.stream()
                .map(r -> new FunnelPerson(names.getOrDefault(r.userId(), new PersonView(r.userId(), null)),
                        r.assigned(), r.contacted(), r.interested(), r.signedUp()))
                .toList();
        return new FunnelView(d.kind(), d.name(), d.state(), areas, people);
    }

    /** This month's Mapbox requests and the cap (anyone on the field team: the scan shows it too). */
    @Transactional(readOnly = true)
    public UsageView usage(UUID caller) {
        requireTeam(caller);
        return usageView();
    }

    private UsageView usageView() {
        String month = scanner.month();
        return new UsageView(month, store.used(month), scanner.monthlyCap());
    }

    // ---- Helpers ---------------------------------------------------------------------------------------------------

    private TeamRole requireTeam(UUID caller) {
        TeamRole role = users.teamRole(caller);
        if (!role.onTeam()) {
            throw ApiException.notFound("Page");
        }
        return role;
    }

    /**
     * 429 TOO_MANY_REQUESTS (with Retry-After) past app.leads.scans-per-hour scans by one person in an hour (60 by
     * default: a scan costs 40 to 150 Mapbox requests, so one person can't use up the month alone). A scan refused
     * before searching gives its count back. If Redis doesn't answer, the scan goes ahead (the monthly cap still holds).
     */
    private void requireScansLeft(UUID caller) {
        String key = "lead-scans:" + caller;
        try {
            if (!limits.tryHit(key, scansPerHour, Duration.ofHours(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "Too many areas searched this hour. Wait a while and try again.")
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the lead-scan count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }

    private void giveBackScan(UUID caller) {
        try {
            limits.giveBack("lead-scans:" + caller);
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't take back a lead-scan count ({})", redisDown.getClass().getSimpleName());
        }
    }

    private LeadView leadView(Lead l, Map<UUID, PersonView> people) {
        return new LeadView(l.status(), l.note(), person(people, l.assignedTo()), l.followUpOn(), l.whatsappOk(),
                l.whatsappOkAt(), person(people, l.whatsappOkBy()), l.signedUpAt(), person(people, l.creditedTo()),
                l.version(), l.updatedAt(), person(people, l.updatedBy()), l.forgottenAt(), l.forgottenReason());
    }

    private Map<UUID, PersonView> people(Collection<Lead> leads) {
        Set<UUID> ids = new HashSet<>();
        for (Lead l : leads) {
            ids.add(l.assignedTo());
            ids.add(l.whatsappOkBy());
            ids.add(l.creditedTo());
            ids.add(l.updatedBy());
        }
        return names(ids);
    }

    private Map<UUID, PersonView> names(Collection<UUID> ids) {
        Set<UUID> wanted = new HashSet<>(ids);
        wanted.remove(null);
        Map<UUID, PersonView> out = new HashMap<>();
        if (!wanted.isEmpty()) {
            users.find(wanted).forEach((id, p) -> out.put(id, new PersonView(id, p.name())));
        }
        return out;
    }

    private static PersonView person(Map<UUID, PersonView> people, UUID id) {
        return id == null ? null : people.getOrDefault(id, new PersonView(id, null));
    }

    private static String nameOf(Map<UUID, PersonView> people, UUID id) {
        if (id == null) {
            return null;
        }
        PersonView p = people.get(id);
        return p == null || p.name() == null ? "Someone who left the team" : p.name();
    }

    private ApiException changed(Lead now) {
        Map<String, Object> details = new HashMap<>();
        if (now != null) {
            details.put("lead", leadView(now, people(List.of(now))));
        }
        return new ApiException(HttpStatus.CONFLICT, "LEAD_CHANGED",
                "Someone else changed this lead just now. Check it and save again.", details);
    }

    private static ApiException superAdminOnly() {
        return new ApiException(HttpStatus.FORBIDDEN, "SUPER_ADMIN_ONLY", "Only a super admin can do this.");
    }

    private static ApiException invalid(String field) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of(field, "not valid"));
    }

    private static String text(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private static UUID uuid(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static List<Lead> concat(Collection<Lead> a, Collection<Lead> b) {
        List<Lead> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }
}

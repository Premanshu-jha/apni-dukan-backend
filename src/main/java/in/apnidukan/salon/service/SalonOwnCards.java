package in.apnidukan.salon.service;

import com.github.benmanes.caffeine.cache.Caffeine;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.notify.LockScreenName;
import in.apnidukan.salon.api.SalonOwnCardViews.CardState;
import in.apnidukan.salon.api.SalonOwnCardViews.CardView;
import in.apnidukan.salon.api.SalonOwnCardViews.NextCard;
import in.apnidukan.salon.api.SalonOwnCardViews.OwnerCard;
import in.apnidukan.salon.api.SalonOwnCardViews.OwnerCards;
import in.apnidukan.salon.api.SalonOwnCardViews.Photo;
import in.apnidukan.salon.api.SalonOwnCardViews.Refused;
import in.apnidukan.salon.api.SalonOwnCardViews.SetCard;
import in.apnidukan.salon.api.SalonOwnCardViews.TakenOff;
import in.apnidukan.salon.api.SalonOwnCardViews.Total;
import in.apnidukan.salon.api.SalonOwnCardViews.Totals;
import in.apnidukan.salon.api.SalonWebPageViews.WebService;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardDesign;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardLine;
import in.apnidukan.salon.domain.CardSalon;
import in.apnidukan.salon.domain.PriceWords;
import in.apnidukan.salon.domain.PrivateTotal;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonPlan;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.domain.SocialLink;
import in.apnidukan.salon.repo.CardHideStore;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.CardSendStore.Outgoing;
import in.apnidukan.salon.repo.SalonAdStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A salon's own cards for its come-back reminders and birthday wishes in the app: the owner chooses, and each message
 * takes the card of that moment with it (WalkInWhatsApp). A third one is its ad for people near it (SalonAds): made here in
 * the same way. The server keeps a design's number, words, a photo of the salon and a link;
 * the apps draw. Never on WhatsApp.
 *
 * <p><b>The plan, in one place</b> ({@link CardKind#on}): Grow, Pro and the free trial (which is Pro) have the messages and so
 * the cards; only Pro and the trial have the ad. Nothing is done when the plan changes: at the end of the trial, on Start, the card stays saved and goes with
 * nothing, and with Grow or Pro again it goes again by itself. The same while the salon is suspended or checked again.
 * Before its first approval a salon may choose, as its trial is still to come. A pause of online bookings changes nothing for
 * the messages; the ad isn't shown meanwhile.
 * Closed or handed over, the cards end (SalonShopChanges).
 *
 * <p><b>His own picture and words</b> are checked before anyone sees them (CardChecks): until then they are the next card,
 * and the one he has now goes on. What was found fine once isn't checked again.
 */
@Service
public class SalonOwnCards {

    /** Letters in his own words, as in a message's line (SalonWhatsApp). */
    static final int WORDS_MAX = SalonWhatsApp.LINE_MAX;
    static final Duration COUNTED = Duration.ofDays(30);
    /** They change at midnight, and the key has the day. */
    static final Duration TOTALS_KEPT = Duration.ofDays(1);

    /** So many people must have seen the ad before we say anything about how it does. */
    static final int ENOUGH_PEOPLE = 100;

    /**
     * @param ad    the card for new people he has now; its totals depend on how it looks. Null: none
     * @param until the last midnight: his totals change once a day
     */
    private record Whose(UUID shopId, UUID ownerId, UUID ad, Instant until) {
    }

    private record Counted(Map<CardKind, CardSendStore.Totals> sent, SalonAdStore.Totals ad) {
    }

    /** Zero-width (non-)joiners: Telugu and Hindi keyboards put them inside words. */
    private static final Pattern JOINERS = Pattern.compile("[\\u200C\\u200D]");
    private static final Pattern LOOSE_JOINERS = Pattern.compile(
            "(?<![\\p{L}\\p{M}])[\\u200C\\u200D]+|[\\u200C\\u200D]+(?![\\p{L}\\p{M}])");

    private final SalonAccess access;
    private final ShopMemberships memberships;
    private final ShopDirectory shops;
    private final SalonFeatures features;
    private final SalonOwnCardStore store;
    private final CardSendStore sends;
    private final CardHideStore hides;
    private final SalonAdStore ads;
    private final SalonSetups setups;
    private final FileRefs files;
    private final UserDirectory users;
    private final CardChecks checks;
    /** 1 to 3 s for the biggest salon, and the page is asked again every 15 s while a check runs. */
    private final OneLoad<Whose, Counted> totals;
    private final Clock clock;

    public SalonOwnCards(SalonAccess access, ShopMemberships memberships, ShopDirectory shops, SalonFeatures features,
                         SalonOwnCardStore store, CardSendStore sends, CardHideStore hides, SalonAdStore ads,
                         SalonSetups setups, FileRefs files, UserDirectory users,
                         CardChecks checks, Clock clock) {
        this.access = access;
        this.memberships = memberships;
        this.shops = shops;
        this.features = features;
        this.store = store;
        this.sends = sends;
        this.hides = hides;
        this.ads = ads;
        this.setups = setups;
        this.files = files;
        this.users = users;
        this.checks = checks;
        this.totals = new OneLoad<>(Caffeine.newBuilder().maximumSize(5_000).expireAfterWrite(TOTALS_KEPT)
                .ticker(() -> TimeUnit.MILLISECONDS.toNanos(clock.millis())).build());
        this.clock = clock;
    }

    /** Whether a salon on this plan sends reminders and wishes, and its cards with them. */
    static boolean sends(SalonPlan plan) {
        return CardKind.NEXT_VISIT.on(plan);
    }

    private boolean canChoose(UUID shopId, CardKind kind, SalonPlan plan) {
        return kind.on(plan) || !shops.needsEditCode(shopId);   // never approved yet: its trial is to come
    }

    // ---------- the owner ----------

    /** Owner only (403 OWNER_ONLY). */
    @Transactional(readOnly = true)
    public OwnerCards get(UUID userId) {
        return view(access.owner(userId).shopId(), userId);
    }

    /** Reads what he typed, and saves nothing. 400 CARD_LINK. */
    @Transactional(readOnly = true)
    public SocialLink link(UUID userId, String typed) {
        access.owner(userId);
        return link(typed);
    }

    /**
     * "Use this" (the answer is read after it is written, by get: nothing slow while the salon is held): this is the card from the next message on; what was sent keeps the card it went with. The salon's and
     * the owner's rows are held, so two phones at once are one after the other (the last card stays, whole), and a closing
     * or a hand-over either sees this card and ends it, or went first and this is refused. The same card again changes
     * nothing.
     */
    @Transactional
    public void save(UUID userId, CardKind kind, SetCard in) {
        UUID shopId = access.owner(userId).shopId();
        SocialLink link = in.link() == null || in.link().isBlank() ? null : link(in.link());
        hold(shopId, userId);
        requirePlan(shopId, kind);
        CardContent content = content(shopId, userId, kind, in, link);
        boolean on = in.on() == null || in.on();
        SalonCard now = store.current(shopId, kind).orElse(null);
        if (store.takenOff(shopId, userId).stream().anyMatch(off -> sharesWhatWasWrong(off, content))) {
            throw takenOff();
        }
        CardChecks.Unchecked unchecked = checks.unchecked(shopId, userId, content, now());
        if (unchecked.any()) {
            checks.start(shopId, userId, kind, content, unchecked, on, now());
            return;
        }
        checks.drop(shopId, kind, now());   // he chose something else than what is being checked
        if (now != null && now.content().equals(content)) {
            turn(now, on);
        } else {
            Instant at = now();
            // Changed while it is on: "On since" stays
            Instant since = !on ? null : now != null && now.on() ? now.onSince() : at;
            UUID id = UUID.randomUUID();
            store.replace(new SalonCard(id, shopId, kind, userId, content, SalonCard.Check.OK, true, since, at, null, null));
            hides.inherit(id);
        }
    }

    /** Stops the card (any plan) or turns it on again. 404 NO_CARD. */
    @Transactional
    public void setOn(UUID userId, CardKind kind, boolean on) {
        UUID shopId = access.owner(userId).shopId();
        hold(shopId, userId);
        SalonCard card = store.current(shopId, kind).orElse(null);
        SalonOwnCardStore.Next next = store.next(shopId, kind).orElse(null);
        if (card == null && next == null) {
            throw noCard();
        }
        if (on) {
            requirePlan(shopId, kind);
            if (card != null && card.takenOff() != null) {
                throw takenOff();
            }
        }
        if (card != null) {
            turn(card, on);
        }
        if (next != null) {   // stopped while the new one is being checked: it doesn't start by itself
            store.nextGoesOn(next.card().id(), on);
        }
    }

    /** The number on his card, or off it; nothing else changes, and what is being checked goes on. 404 NO_CARD. */
    @Transactional
    public void showPhone(UUID userId, CardKind kind, boolean show) {
        UUID shopId = access.owner(userId).shopId();
        if (kind == CardKind.BIRTHDAY) {
            throw SalonCalendar.invalid("showPhone", "a birthday card has no phone number");
        }
        hold(shopId, userId);
        if (store.current(shopId, kind).isEmpty() && store.next(shopId, kind).isEmpty()) {
            throw noCard();
        }
        if (show) {
            requirePlan(shopId, kind);
        }
        store.showPhone(shopId, kind, show);
    }

    /** What is being checked, or was refused, is put away; the card he has now stays as it is. */
    @Transactional
    public void dropNext(UUID userId, CardKind kind) {
        UUID shopId = access.owner(userId).shopId();
        hold(shopId, userId);
        checks.drop(shopId, kind, now());
    }

    /** "Is this a mistake? Tell us", once a refusal. 409 NOTHING_REFUSED. */
    @Transactional
    public void ask(UUID userId, CardKind kind) {
        UUID shopId = access.owner(userId).shopId();
        hold(shopId, userId);
        checks.ask(shopId, kind, now());
    }

    /** The salon has no card of this kind any more (any plan); his number leaves the ones already sent. */
    @Transactional
    public void remove(UUID userId, CardKind kind) {
        UUID shopId = access.owner(userId).shopId();
        hold(shopId, userId);
        store.retireCurrent(shopId, kind, now());
        checks.drop(shopId, kind, now());
    }

    private void hold(UUID shopId, UUID userId) {
        if (!memberships.lockOwner(shopId, userId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can do this.");
        }
    }

    private void requirePlan(UUID shopId, CardKind kind) {
        if (!canChoose(shopId, kind, features.plan(shopId))) {
            throw SalonWhatsApp.planFeature();
        }
    }

    private void turn(SalonCard card, boolean on) {
        if (card.on() != on) {
            store.turn(card.id(), on ? now() : null);
        }
    }

    /** What our team took off can't come back as another card: the same picture, words or link, or the very same card. */
    static boolean sharesWhatWasWrong(SalonCard off, CardContent c) {
        CardContent old = off.content();
        return switch (off.takenOff().reason()) {
            case PICTURE -> old.photoFileId() != null && old.photoFileId().equals(c.photoFileId());
            case WORDS -> old.words() != null && old.words().equals(c.words());
            case LINK -> old.link() != null && old.link().equals(c.link());
            case RULES -> old.equals(c);
        };
    }

    // ---------- what he may choose ----------

    private CardContent content(UUID shopId, UUID ownerId, CardKind kind, SetCard in, SocialLink link) {
        boolean showPhone = Boolean.TRUE.equals(in.showPhone());
        CardSalon salon = salon(shopId);
        CardDesign design = CardDesign.choice(in.design(), kind, salon == CardSalon.SPA)
                .orElseThrow(() -> SalonCalendar.invalid("design", "isn't one for this card"));
        if (kind == CardKind.BIRTHDAY && link != null) {
            throw SalonCalendar.invalid("link", "a birthday card has none");
        }
        if (kind == CardKind.BIRTHDAY && showPhone) {
            throw SalonCalendar.invalid("showPhone", "a birthday card has no phone number");
        }
        boolean own = design == CardDesign.OWN;
        if (own) {
            checks.keepPicture(shopId, ownerId, in.photoFileId());
        } else if (in.photoFileId() != null && photoIds(shopId).stream().noneMatch(in.photoFileId()::equals)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PHOTO_NOT_APPROVED",
                    "Choose one of the salon's approved photos.");
        }
        CardLine line = null;
        String words = null;
        if (design.words()) {
            words = in.words() == null || in.words().isBlank() ? null : words(in.words());
            line = in.line();
            if (words != null && line != null || words == null && line == null && !own) {   // under his own picture: none is fine
                throw SalonCalendar.invalid(line == null ? "line" : "words",
                        line == null ? "choose a line, or write your own words" : "send a line or words, not both");
            }
            if (line != null) {
                requireLineFits(shopId, kind, line, salon);
            }
        }
        return new CardContent(design.number(), line, words, in.photoFileId(), in.photoFileId() != null
                && (Boolean.TRUE.equals(in.madeWithAi()) || foundMadeWithAi(shopId, in.photoFileId())), showPhone, link,
                design == CardDesign.PRICES ? priced(shopId, in.services()) : List.of());
    }

    /** One to three of the services customers can book there, each once: what nobody does isn't on the ad. */
    private List<UUID> priced(UUID shopId, List<UUID> chosen) {
        Set<UUID> offered = setups.of(shopId).bookable().stream().map(BookedService::serviceId).collect(Collectors.toSet());
        if (chosen.isEmpty() || new HashSet<>(chosen).size() < chosen.size() || !offered.containsAll(chosen)) {
            throw SalonCalendar.invalid("services", "choose 1 to " + CardContent.MOST_PRICES + " services that somebody at the salon does");
        }
        return chosen;
    }

    /**
     * Whose prices the card shows now: those he chose that are still among {@code offered}, in his order; when none is, the
     * first ones there. Never one the salon doesn't have.
     */
    static List<BookedService> priced(CardContent c, List<BookedService> offered) {
        if (c.design() != CardDesign.PRICES.number()) {
            return List.of();
        }
        List<BookedService> his = c.services().stream().flatMap(id -> offered.stream().filter(s -> s.serviceId().equals(id)))
                .toList();
        return his.isEmpty() ? offered.stream().limit(CardContent.MOST_PRICES).toList() : his;
    }

    /** These services at their prices of this moment, each with the offer it is really cheaper in, if any. */
    static List<WebService> prices(SalonSetups.Setup setup, List<BookedService> services, Instant now) {
        List<SalonOffer> offers = SalonWebPageReads.stillToCome(setup, LocalDate.ofInstant(now, SalonTime.ZONE),
                LocalTime.ofInstant(now, SalonTime.ZONE).toSecondOfDay() / 60);
        return services.stream().map(s -> SalonWebPageReads.service(setup, s, offers)).toList();
    }

    /** Whatever he ticks: the file said so when it came, or the check or our team found it. */
    private boolean foundMadeWithAi(UUID shopId, UUID photo) {
        return files.saysMadeWithAi(photo) || store.foundMadeWithAi(shopId, photo);
    }

    /** What a card needs to know of the salon's kind. */
    private CardSalon salon(UUID shopId) {
        return shops.find(shopId).map(s -> CardSalon.of(s.category(), s.level())).orElse(CardSalon.UNISEX);
    }

    private void requireLineFits(UUID shopId, CardKind kind, CardLine line, CardSalon salon) {
        if (!salon.has(line, kind) || line != trueLine(shopId, line)) {
            throw SalonCalendar.invalid("line", "isn't one for this salon's card");
        }
    }

    /** The line that is true of the salon now (CardLine.trueFor). */
    private CardLine trueLine(UUID shopId, CardLine line) {
        return switch (line) {
            case SERVICES -> line.trueFor(services(shopId).size(), true);
            case BRIDAL -> line.trueFor(CardLine.FEWEST_SERVICES, store.bridal(shopId));
            default -> line;
        };
    }

    private List<String> services(UUID shopId) {
        return store.firstServices(shopId, CardLine.MOST_SERVICES);
    }

    /**
     * His own words, by the rules of a message's line (SalonWhatsApp.line), with their own codes for the two mistakes the
     * app helps with. The joiners of Telugu and Hindi typing are kept inside a word, and nothing hides behind one: every
     * rule reads the words without them.
     */
    static String words(String typed) {
        String kept = LOOSE_JOINERS.matcher(typed).replaceAll("");
        String plain = JOINERS.matcher(kept).replaceAll("");
        String tidy = in.apnidukan.common.text.TextCleaner.tidy(plain);
        if (WalkInWhatsApp.SIX_DIGITS.matcher(tidy).find()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CARD_WORDS_PHONE",
                    "The words can't have a phone number. Use \"Show my number\" instead.");
        }
        if (LockScreenName.hasLink(tidy)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CARD_WORDS_LINK", "The words can't have a link in them.");
        }
        if (PriceWords.in(tidy)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CARD_WORDS_PRICE",
                    "Prices and discounts go in Offers, not in the words.");
        }
        String clean = SalonWhatsApp.line("words", plain);
        if (kept.equals(plain)) {
            return clean;
        }
        String joined = in.apnidukan.common.text.TextCleaner.tidy(kept);
        if (joined.codePointCount(0, joined.length()) > WORDS_MAX) {
            throw SalonCalendar.invalid("words", "must be at most " + WORDS_MAX + " characters");
        }
        return joined;
    }

    private static SocialLink link(String typed) {
        SocialLink.Read read = SocialLink.read(typed);
        if (read.link() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CARD_LINK",
                    "This link can't be used. Paste a link to your own video or page on a social media site.",
                    Map.of("reason", read.refusal().name()));
        }
        return read.link();
    }

    private static ApiException noCard() {
        return new ApiException(HttpStatus.NOT_FOUND, "NO_CARD", "You haven't chosen a card yet.");
    }

    private static ApiException takenOff() {
        return new ApiException(HttpStatus.CONFLICT, "CARD_TAKEN_OFF",
                "Our team took this card off. Choose another one, or write to us.");
    }

    /** The photos customers see of the salon now, the front one first. */
    private List<UUID> photoIds(UUID shopId) {
        List<UUID> out = new ArrayList<>();
        // A salon never approved shows its front photo to nobody: nobody has looked at it
        if (shops.needsEditCode(shopId)) {
            shops.find(shopId).map(ShopCard::shopPhotoFileId).ifPresent(out::add);
        }
        shops.salonLooks(shopId).insidePhotoFileIds().stream().filter(id -> !out.contains(id)).forEach(out::add);
        return out;
    }

    // ---------- what he sees ----------

    private OwnerCards view(UUID shopId, UUID ownerId) {
        SalonPlan plan = features.plan(shopId);
        List<UUID> photos = photoIds(shopId);
        Map<CardKind, SalonCard> cards = store.current(shopId).stream()
                .collect(Collectors.toMap(SalonCard::kind, Function.identity()));
        Map<CardKind, SalonOwnCardStore.Next> nexts = store.next(shopId).stream()
                .collect(Collectors.toMap(n -> n.card().kind(), Function.identity()));
        List<UUID> pictures = Stream.concat(photos.stream(), Stream.concat(cards.values().stream(),
                        nexts.values().stream().map(SalonOwnCardStore.Next::card)).map(SalonCard::content)
                .filter(CardContent::own).map(CardContent::photoFileId)).distinct().toList();
        Map<UUID, String> urls = pictures.isEmpty() ? Map.of() : files.links(pictures);
        SalonCard ad = cards.get(CardKind.NEW_PEOPLE);
        Instant until = Availability.dayStart(LocalDate.ofInstant(now(), SalonTime.ZONE));
        Counted counted = cards.isEmpty() ? new Counted(Map.of(), SalonAdStore.Totals.NONE)
                : totals.get(new Whose(shopId, ownerId, ad == null ? null : ad.id(), until), () -> counted(shopId, ownerId, ad, until));
        SalonSetups.Current current = setups.current(shopId);
        List<BookedService> offered = current.setup().bookable();
        UUID front = shops.find(shopId).map(ShopCard::shopPhotoFileId).filter(photos::contains).orElse(null);
        Set<UUID> ai = madeWithAi(shopId);
        List<OwnerCard> out = Arrays.stream(CardKind.values()).map(kind -> {
            SalonCard c = cards.get(kind);
            NextCard next = nexts.containsKey(kind) ? next(nexts.get(kind), photos, urls, front, ai, offered) : null;
            boolean canChoose = canChoose(shopId, kind, plan);
            boolean fewPeople = kind == CardKind.NEW_PEOPLE && counted.ad().shown() < ENOUGH_PEOPLE;
            if (c == null) {
                return new OwnerCard(kind, next == null ? CardState.NONE : next.state() == SalonCard.Check.CHECKING
                        ? CardState.CHECKING : CardState.REFUSED, null, null, null, null, next, null, canChoose,
                        fewPeople, false);
            }
            return new OwnerCard(kind, state(c, plan, current), c.onSince(), c.check(), TakenOff.of(c.takenOff()),
                    drawn(c.content(), photos, urls, front, ai, offered), next, kind == CardKind.NEW_PEOPLE
                    ? totals(counted.ad()) : totals(kind, counted.sent().getOrDefault(kind, CardSendStore.Totals.NONE)),
                    canChoose, fewPeople, kind == CardKind.NEW_PEOPLE && counted.ad().thisShown() >= ENOUGH_PEOPLE
                    && counted.ad().thisBooked() < PrivateTotal.FIRST);
        }).toList();
        return new OwnerCards(sends(plan), canChoose(shopId, CardKind.NEXT_VISIT, plan), out,
                photos.stream().filter(urls::containsKey)
                        .map(id -> new Photo(id, urls.get(id), id.equals(front))).toList(),
                salon(shopId), services(shopId), store.bridal(shopId), checks.allowed(shopId, ownerId, now()),
                prices(current.setup(), offered, now()), LocalDate.ofInstant(now(), SalonTime.ZONE));
    }

    private Counted counted(UUID shopId, UUID ownerId, SalonCard ad, Instant until) {
        Instant since = until.minus(COUNTED);
        return new Counted(sends.totals(shopId, ownerId, since, until),
                ad == null ? SalonAdStore.Totals.NONE : ads.totals(shopId, ownerId, ad.content(), since, until));
    }

    private static CardView drawn(CardContent x, List<UUID> photos, Map<UUID, String> urls, UUID front, Set<UUID> ai,
                                  List<BookedService> offered) {
        boolean gone = x.photoFileId() != null && !x.own() && !photos.contains(x.photoFileId());
        UUID photo = gone ? front : x.photoFileId();
        return new CardView(x.design(), x.line(), x.words(), x.photoFileId(), photo == null ? null : urls.get(photo), gone,
                !gone && x.madeWithAi() || photo != null && ai.contains(photo), x.showPhone(), x.link(),
                priced(x, offered).stream().map(BookedService::serviceId).toList());
    }

    private NextCard next(SalonOwnCardStore.Next n, List<UUID> photos, Map<UUID, String> urls, UUID front, Set<UUID> ai,
                          List<BookedService> offered) {
        CardCheck check = checks.of(n.card());
        boolean refused = n.card().check() == SalonCard.Check.REFUSED;
        return new NextCard(n.card().check(), check.state() == CardCheck.State.PERSON, check.readyAt() == null, n.goesOn(),
                refused ? new Refused(check.part(), check.reason()) : null, check.canAsk(), check.createdAt(),
                drawn(n.card().content(), photos, check.locked() ? Map.of() : urls, front, ai, offered));
    }

    /** Whether this card, the salon's now, goes with its messages at this moment, or is shown. */
    boolean isOn(SalonCard c) {
        return state(c, features.plan(c.shopId()), setups.current(c.shopId())) == CardState.ON;
    }

    private CardState state(SalonCard c, SalonPlan plan, SalonSetups.Current current) {
        if (c.takenOff() != null) {
            return CardState.TAKEN_OFF;
        }
        if (!c.on()) {
            return CardState.OFF;
        }
        if (c.hiddenAt() != null) {
            return CardState.HIDDEN;
        }
        if (shops.find(c.shopId()).filter(s -> "APPROVED".equals(s.status())).isEmpty()) {
            return shops.needsEditCode(c.shopId()) ? CardState.OFF_THE_APP : CardState.NOT_LIVE;
        }
        if (!c.kind().on(plan)) {
            return CardState.PLAN;
        }
        if (c.kind() == CardKind.NEW_PEOPLE) {
            return current.pausedAt(now()) ? CardState.PAUSED : NearbyAds.bookable(current, now()) ? CardState.ON
                    : CardState.NOT_BOOKABLE;
        }
        return c.kind() == CardKind.NEXT_VISIT && !store.reminds(c.shopId()) ? CardState.REMINDERS_OFF : CardState.ON;
    }

    private static Totals totals(CardKind kind, CardSendStore.Totals t) {
        boolean visit = kind == CardKind.NEXT_VISIT;
        return new Totals(Total.of(t.shown()), Total.of(t.opened()), visit ? Total.of(t.link()) : null,
                visit ? Total.of(t.called()) : null, visit ? Total.of(t.booked()) : null);
    }

    private static Totals totals(SalonAdStore.Totals t) {
        return new Totals(Total.of(t.shown()), Total.of(t.opened()), Total.of(t.link()), Total.of(t.called()),
                Total.of(t.booked()));
    }

    // ---------- with the messages ----------

    /**
     * A card that goes out, as it is at this moment.
     * @param photoFileId the photo it shows now, the front one when the chosen one is gone; null: none
     * @param madeWithAi  that photo must say so
     */
    record Going(SalonCard card, CardLine line, List<String> services, UUID photoFileId, boolean madeWithAi) {
        Going {
            services = List.copyOf(services);
        }
    }

    /**
     * The salon's card of this kind while it goes out; empty: its plan has none, he stopped it, or our team took it off. A
     * line that isn't true of the salon any more, and a photo that isn't there, are put right here (CardLine.trueFor,
     * SalonOwnCardStore.photoNow).
     */
    Optional<Going> going(UUID shopId, CardKind kind, SalonPlan plan) {
        if (!sends(plan)) {
            return Optional.empty();
        }
        return store.current(shopId, kind).filter(SalonCard::goesOut).map(c -> {
            CardLine line = c.content().line() == null ? null : trueLine(shopId, c.content().line());
            UUID photo = c.content().own() ? c.content().photoFileId() : store.photoNow(shopId, c.content().photoFileId());
            return new Going(c, line, line == CardLine.SERVICES ? services(shopId) : List.of(), photo,
                    photo != null && madeWithAi(shopId).contains(photo));
        });
    }

    /** The card to go with one message now; empty: the message goes with words only. */
    Optional<Outgoing> outgoing(UUID shopId, CardKind kind, SalonPlan plan) {
        return going(shopId, kind, plan).map(g -> new Outgoing(UUID.randomUUID(), g.card().id(), shopId, kind, g.line(),
                g.services(), g.photoFileId()));
    }

    /** The card for the next visit, for the salon's web page: while it really goes out, so not without any come-back time. */
    Optional<Going> onWebPage(UUID shopId) {
        return going(shopId, CardKind.NEXT_VISIT, features.plan(shopId)).filter(g -> store.reminds(shopId));
    }

    /** The photos known to be made with AI: each says so on every card, and none may stand for the salon, where nothing says it. */
    Set<UUID> madeWithAi(UUID shopId) {
        return store.madeWithAi(shopId);
    }

    /** It went: in the transaction that writes the message. */
    void sent(Outgoing card, UUID userId, Instant now) {
        sends.add(card, userId, now);
    }

    /**
     * The number on the live salon's page: its owner's, while a card of his with "Show my number" goes with the reminders, or
     * is his ad; else null.
     */
    String phoneShown(UUID shopId) {
        List<SalonCard> with = store.current(shopId).stream().filter(c -> c.goesOut() && c.content().showPhone()).toList();
        if (with.isEmpty()) {
            return null;
        }
        SalonPlan plan = features.plan(shopId);
        return with.stream().filter(c -> c.kind().on(plan) && (c.kind() == CardKind.NEW_PEOPLE || store.reminds(shopId)))
                .findFirst().map(c -> phoneOf(c.ownerId())).orElse(null);
    }

    String phoneOf(UUID ownerId) {
        UserDirectory.Person p = users.find(List.of(ownerId)).get(ownerId);
        return p == null ? null : p.phone();
    }

    /** What the database stores. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.PriceAnswerViews.DecidePrices;
import in.apnidukan.salon.api.PriceAnswerViews.PriceSalon;
import in.apnidukan.salon.api.PublicNumberViews.CalledNumber;
import in.apnidukan.salon.api.PublicNumberViews.NumberToCall;
import in.apnidukan.salon.api.PublicNumberViews.TakeNumberOff;
import in.apnidukan.salon.api.SalonPageViews.Decided;
import in.apnidukan.salon.api.SalonPageViews.FoundSalon;
import in.apnidukan.salon.api.SalonPageViews.HideWomen;
import in.apnidukan.salon.api.SalonPageViews.LockShopPhoto;
import in.apnidukan.salon.api.SalonPageViews.NoWords;
import in.apnidukan.salon.api.SalonPageViews.Note;
import in.apnidukan.salon.api.SalonPageViews.ShopPhoto;
import in.apnidukan.salon.api.SalonPageViews.TakeLandmarkOff;
import in.apnidukan.salon.api.SalonPageViews.TakeShopPhotoOff;
import in.apnidukan.salon.api.SalonPageViews.TeamPage;
import in.apnidukan.salon.api.SalonPageViews.TeamWomen;
import in.apnidukan.salon.api.SalonPageViews.TeamWords;
import in.apnidukan.salon.api.SalonPageViews.WaitingCounts;
import in.apnidukan.salon.api.WorkPhotoViews.DecidePhoto;
import in.apnidukan.salon.api.WorkPhotoViews.TeamPhoto;
import in.apnidukan.salon.api.WorkPhotoViews.TeamPhotos;
import in.apnidukan.salon.api.WorkPhotoViews.ToldUs;
import in.apnidukan.salon.service.PriceAnswerDesk;
import in.apnidukan.salon.service.SalonChecksDesk;
import in.apnidukan.salon.service.SalonPageDesk;
import in.apnidukan.salon.service.WorkPhotoDesk;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** The admin website: "Salon checks", for support people and super admins (403 SUPPORT_ONLY). Each list has {@code page}, from 1, 50 a page. */
@RestController
@RequestMapping("/api/v1/admin/salon-checks")
public class AdminSalonPageController {

    private final SalonPageDesk desk;
    private final WorkPhotoDesk photos;
    private final PriceAnswerDesk prices;
    private final SalonChecksDesk salons;
    private final CurrentUserProvider currentUser;

    public AdminSalonPageController(SalonPageDesk desk, WorkPhotoDesk photos, PriceAnswerDesk prices,
                                    SalonChecksDesk salons, CurrentUserProvider currentUser) {
        this.salons = salons;
        this.desk = desk;
        this.photos = photos;
        this.prices = prices;
        this.currentUser = currentUser;
    }

    @GetMapping("/counts")
    public WaitingCounts counts() {
        return desk.counts(me());
    }

    /** Work photos to decide on, the soonest due first. */
    @GetMapping("/photos")
    public TeamPhotos photos(@RequestParam(defaultValue = "1") int page) {
        return photos.waiting(me(), page);
    }

    /** What we took or kept off in the last 30 days: BACK undoes it. */
    @GetMapping("/photos/taken-off")
    public TeamPhotos takenOff(@RequestParam(defaultValue = "1") int page) {
        return photos.takenOff(me(), page);
    }

    @GetMapping("/salons/{shopId}/photos")
    public TeamPhotos photosOf(@PathVariable UUID shopId) {
        return photos.ofSalon(me(), shopId);
    }

    /** Everything our team decided about this salon's page. */
    @GetMapping("/salons/{shopId}/decisions")
    public List<Decided> decisions(@PathVariable UUID shopId, @RequestParam(defaultValue = "1") int page) {
        return photos.decisions(me(), shopId, page);
    }

    /** One the list doesn't show, after a warning. */
    @PostMapping("/photos/{id}/show")
    public TeamPhoto show(@PathVariable UUID id) {
        return photos.show(me(), id);
    }

    /** 404 PHOTO_NOT_FOUND; 409 PHOTO_OVER: somebody else decided this; 400 for OFF without a reason, or FALSE_REPORT without whose. */
    @PostMapping("/photos/{id}/decide")
    public TeamPhotos decide(@PathVariable UUID id, @Valid @RequestBody DecidePhoto body) {
        return photos.decide(me(), id, body);
    }

    /** Its owner hears now what he wasn't told when we decided. 409 NOTHING_TO_TELL. */
    @PostMapping("/photos/{id}/tell-owner")
    public TeamPhotos tellOwner(@PathVariable UUID id) {
        return photos.tellOwner(me(), id);
    }

    /** We were told of it by email, phone or chat. 404 PHOTO_NOT_FOUND; 409 PHOTO_OVER: it isn't on the page. */
    @PostMapping("/photos/{id}/told")
    public TeamPhotos told(@PathVariable UUID id, @Valid @RequestBody ToldUs body) {
        return photos.told(me(), id, body.reason(), body.how(), body.at(), body.note());
    }

    /** The salon's outside and inside photos: those customers see now first, then the others it has. 404 SALON_NOT_FOUND. */
    @GetMapping("/salons/{shopId}/shop-photos")
    public List<ShopPhoto> shopPhotos(@PathVariable UUID shopId) {
        return salons.shopPhotos(me(), shopId);
    }

    /** One of them off at once; the salon stays live and the owner is asked for another. 409 PHOTO_OVER: customers don't see it. */
    @PostMapping("/salons/{shopId}/shop-photos/{photoId}/take-off")
    public List<ShopPhoto> takeShopPhotoOff(@PathVariable UUID shopId, @PathVariable UUID photoId, @Valid @RequestBody TakeShopPhotoOff body) {
        return salons.takeShopPhotoOff(me(), shopId, photoId, body.reason(), body.note());
    }

    /** Nobody may see it any more: off, if it was shown, and locked away, by the written procedure. 409 PHOTO_OVER: gone, or locked already. */
    @PostMapping("/salons/{shopId}/shop-photos/{photoId}/lock")
    public List<ShopPhoto> lockShopPhoto(@PathVariable UUID shopId, @PathVariable UUID photoId, @Valid @RequestBody LockShopPhoto body) {
        return salons.lockShopPhoto(me(), shopId, photoId, body.note());
    }

    /** Nobody may see it any more: off and locked away, by the written procedure. */
    @PostMapping("/photos/{id}/lock")
    public TeamPhotos lock(@PathVariable UUID id) {
        return photos.lock(me(), id);
    }

    /** Owners' own words a person must decide on. */
    @GetMapping("/words")
    public List<TeamWords> words(@RequestParam(defaultValue = "1") int page) {
        return desk.words(me(), page);
    }

    /** They are shown from now on; the owner is told. 404 CHECK_NOT_FOUND, 409 CHECK_OVER. */
    @PostMapping("/words/{id}/yes")
    public List<TeamWords> wordsYes(@PathVariable UUID id) {
        return desk.wordsYes(me(), id);
    }

    @PostMapping("/words/{id}/no")
    public List<TeamWords> wordsNo(@PathVariable UUID id, @Valid @RequestBody NoWords body) {
        return desk.wordsNo(me(), id, body.reason());
    }

    /** "Women staff" that is hidden or that we took off. */
    @GetMapping("/women-staff")
    public List<TeamWomen> women(@RequestParam(defaultValue = "1") int page) {
        return desk.women(me(), page);
    }

    @GetMapping("/women-staff/{shopId}")
    public TeamWomen women(@PathVariable UUID shopId) {
        return desk.women(me(), shopId);
    }

    /** "Credible: hide it". The owner is told at once, never who told us. 409 WOMEN_STAFF_OVER. */
    @PostMapping("/women-staff/{shopId}/hide")
    public TeamWomen hide(@PathVariable UUID shopId, @Valid @RequestBody HideWomen body) {
        return desk.hideWomen(me(), shopId, body.words());
    }

    /** "It's true: show it again"; after "Take it off": he may tick again. */
    @PostMapping("/women-staff/{shopId}/back")
    public TeamWomen back(@PathVariable UUID shopId) {
        return desk.womenBack(me(), shopId);
    }

    @PostMapping("/women-staff/{shopId}/take-off")
    public TeamWomen takeOff(@PathVariable UUID shopId, @Valid @RequestBody Note body) {
        return desk.takeWomenOff(me(), shopId, body.note());
    }

    /** Salons where several customers say they paid more than their booking said. */
    @GetMapping("/prices")
    public List<PriceSalon> prices(@RequestParam(defaultValue = "1") int page) {
        return prices.waiting(me(), page);
    }

    /** ASKED, EXPLAINED or LATER. 409 PRICES_OVER. */
    @PostMapping("/prices/{shopId}")
    public List<PriceSalon> prices(@PathVariable UUID shopId, @Valid @RequestBody DecidePrices body) {
        return prices.step(me(), shopId, body.step(), body.note());
    }

    /** Landlines to call once. */
    @GetMapping("/numbers")
    public List<NumberToCall> numbers(@RequestParam(defaultValue = "1") int page) {
        return desk.numbers(me(), page);
    }

    /** It is the salon's: customers see it from now on. 409 NUMBER_CHANGED. */
    @PostMapping("/numbers/{shopId}/confirm")
    public List<NumberToCall> numberIsTheirs(@PathVariable UUID shopId, @Valid @RequestBody CalledNumber body) {
        return desk.called(me(), shopId, body.number(), true);
    }

    /** It isn't: the owner is asked again. 409 NUMBER_CHANGED. */
    @PostMapping("/numbers/{shopId}/not-theirs")
    public List<NumberToCall> numberIsnt(@PathVariable UUID shopId, @Valid @RequestBody CalledNumber body) {
        return desk.called(me(), shopId, body.number(), false);
    }

    /** The owner wrote to us that he wants no number for customers: none shows from now on, and new online bookings stop. 409 NUMBER_CHANGED. */
    @PostMapping("/numbers/{shopId}/take-off")
    public TeamPage takeNumberOff(@PathVariable UUID shopId, @Valid @RequestBody TakeNumberOff body) {
        return salons.takeNumberOff(me(), shopId, body.number(), body.note());
    }

    /** "How to find us" isn't right: off the page, and the same words can't come back. The owner is told. 409 LANDMARK_CHANGED. */
    @PostMapping("/salons/{shopId}/landmark/take-off")
    public TeamPage takeLandmarkOff(@PathVariable UUID shopId, @Valid @RequestBody TakeLandmarkOff body) {
        return salons.takeLandmarkOff(me(), shopId, body.landmark(), body.note());
    }

    /** A salon by its number (clozest.in/?from=1001). 404 SALON_NOT_FOUND. */
    @GetMapping("/salons")
    public FoundSalon salon(@RequestParam String code) {
        return salons.byCode(me(), code);
    }

    /** What a salon's page says, and its number. 404 SALON_NOT_FOUND. */
    @GetMapping("/salons/{shopId}/page")
    public TeamPage page(@PathVariable UUID shopId) {
        return salons.page(me(), shopId);
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}

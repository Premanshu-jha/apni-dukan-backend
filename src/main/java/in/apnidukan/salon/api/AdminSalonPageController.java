package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.PublicNumberViews.CalledNumber;
import in.apnidukan.salon.api.PublicNumberViews.NumberToCall;
import in.apnidukan.salon.api.SalonPageViews.HideWomen;
import in.apnidukan.salon.api.SalonPageViews.NoWords;
import in.apnidukan.salon.api.SalonPageViews.Note;
import in.apnidukan.salon.api.SalonPageViews.TeamWomen;
import in.apnidukan.salon.api.SalonPageViews.TeamWords;
import in.apnidukan.salon.api.SalonPageViews.WaitingCounts;
import in.apnidukan.salon.service.SalonPageDesk;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** The admin website: "Salon checks", for support people and super admins (403 SUPPORT_ONLY). */
@RestController
@RequestMapping("/api/v1/admin/salon-checks")
public class AdminSalonPageController {

    private final SalonPageDesk desk;
    private final CurrentUserProvider currentUser;

    public AdminSalonPageController(SalonPageDesk desk, CurrentUserProvider currentUser) {
        this.desk = desk;
        this.currentUser = currentUser;
    }

    @GetMapping("/counts")
    public WaitingCounts counts() {
        return desk.counts(me());
    }

    /** Owners' own words a person must decide on. */
    @GetMapping("/words")
    public List<TeamWords> words() {
        return desk.words(me());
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
    public List<TeamWomen> women() {
        return desk.women(me());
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

    /** Landlines to call once. */
    @GetMapping("/numbers")
    public List<NumberToCall> numbers() {
        return desk.numbers(me());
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

    private UUID me() {
        return currentUser.get().userId();
    }
}

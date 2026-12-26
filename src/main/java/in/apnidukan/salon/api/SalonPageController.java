package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.SalonPageViews.PageView;
import in.apnidukan.salon.api.SalonPageViews.Reply;
import in.apnidukan.salon.api.SalonPageViews.SalonAsCustomer;
import in.apnidukan.salon.api.SalonPageViews.SetGoodToKnow;
import in.apnidukan.salon.api.SalonPageViews.SetKnownFor;
import in.apnidukan.salon.api.SalonPageViews.SetLandmark;
import in.apnidukan.salon.api.SalonPageViews.SetSays;
import in.apnidukan.salon.api.SalonPageViews.ShownAsWoman;
import in.apnidukan.salon.service.SalonPages;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The partner app: "Your salon's page". The owner's only (403 OWNER_ONLY), from sign-up on; but "shown-as-woman" is for
 * each of the staff. Every save answers with the whole page;
 * 409 PAGE_CHANGED when the version sent isn't the one there is.
 */
@RestController
@RequestMapping("/api/v1/salon/page")
public class SalonPageController {

    private final SalonPages pages;
    private final CurrentUserProvider currentUser;

    public SalonPageController(SalonPages pages, CurrentUserProvider currentUser) {
        this.pages = pages;
        this.currentUser = currentUser;
    }

    @GetMapping
    public PageView mine() {
        return pages.mine(me());
    }

    /** "What we stand for": a ready line, his own words (2 to 80 letters), or neither. 400 PAGE_TEXT_REFUSED. */
    @PutMapping("/says")
    public PageView says(@Valid @RequestBody SetSays body) {
        return pages.says(me(), body.version(), body.readyLine(), body.ownWords());
    }

    @PutMapping("/known-for")
    public PageView knownFor(@Valid @RequestBody SetKnownFor body) {
        return pages.knownFor(me(), body.version(), body.serviceIds());
    }

    /** The ticks and "Women staff" together. 409 WOMEN_STAFF_HIDDEN, WOMEN_STAFF_STOPPED. */
    @PutMapping("/good-to-know")
    public PageView goodToKnow(@Valid @RequestBody SetGoodToKnow body) {
        return pages.goodToKnow(me(), body.version(), body.goodToKnow(), body.womenStaff());
    }

    /** For anybody who works in a salon, about themselves: whether customers see "Woman" under their name. */
    @GetMapping("/shown-as-woman")
    public ShownAsWoman shownAsWoman() {
        return pages.shownAsWoman(me());
    }

    /** "Take it off", by herself. Safe to repeat. */
    @DeleteMapping("/shown-as-woman")
    public ShownAsWoman notAWoman() {
        return pages.notAWoman(me());
    }

    /** What is near the door, 2 to 60 letters. 400 PAGE_TEXT_REFUSED; 409 LANDMARK_TAKEN_OFF: our team took these words off. */
    @PutMapping("/landmark")
    public PageView landmark(@Valid @RequestBody SetLandmark body) {
        return pages.landmark(me(), body.version(), body.landmark());
    }

    /** His side while "women staff" is hidden. 409 NOTHING_HIDDEN. */
    @PostMapping("/women-staff/reply")
    public PageView reply(@Valid @RequestBody Reply body) {
        return pages.replyAboutWomen(me(), body.words());
    }

    /** "See it as a customer": what the customer app gets of this salon, live or not. */
    @GetMapping("/as-customer")
    public SalonAsCustomer asCustomer() {
        return pages.asCustomer(me());
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}

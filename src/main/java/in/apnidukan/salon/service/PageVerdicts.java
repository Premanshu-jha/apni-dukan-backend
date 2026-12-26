package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.salon.domain.CardCheck.By;
import in.apnidukan.salon.domain.CardCheck.LockedKind;
import in.apnidukan.salon.domain.CardCheck.WhyLocked;
import in.apnidukan.salon.domain.CardCheck.WhyPerson;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.PageCheck;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.PageCheckStore.Taken;
import in.apnidukan.salon.repo.SalonPageStore;
import in.apnidukan.salon.repo.SalonPageStore.Decision;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Writes what came of a check of the salon's page, the AI's and our team's, in one short transaction each: the salon is held first,
 * as in a save, so a verdict on what he replaced meanwhile writes nothing, and of two verdicts on one check the first stays. The
 * owner is told in the same transaction, in his language.
 */
@Service
class PageVerdicts {

    static final String PAGE = "/setup/page";
    static final String PHOTO_REFUSED = "SALON_WORK_PHOTO_REFUSED";

    private final AppointmentStore appointments;
    private final ShopMemberships memberships;
    private final PageCheckStore checks;
    private final SalonPageStore pages;
    private final WorkPhotoStore photos;
    private final CardVerdicts cards;
    private final Notifications notifications;
    private final Clock clock;

    PageVerdicts(AppointmentStore appointments, ShopMemberships memberships, PageCheckStore checks, SalonPageStore pages,
                 WorkPhotoStore photos, CardVerdicts cards, Notifications notifications, Clock clock) {
        this.appointments = appointments;
        this.memberships = memberships;
        this.checks = checks;
        this.pages = pages;
        this.photos = photos;
        this.cards = cards;
        this.notifications = notifications;
        this.clock = clock;
    }

    /** False: it is about nothing any more, and dropped. Asked just before the AI is. */
    @Transactional
    public boolean stillAsked(PageCheck c) {
        return hold(c);
    }

    /** The AI found nothing wrong. After our team took a photo of his off lately a person looks too: one cut pixel makes it another. */
    @Transactional
    public boolean passed(Taken t, By by) {
        PageCheck c = t.check();
        if (!hold(c)) {
            return false;
        }
        if (!c.words() && checks.takenOffSince(c.shopId(), c.ownerId(), now().minus(CardChecks.MONTH))) {
            return checks.toPerson(t, WhyPerson.TAKEN_OFF, now());
        }
        return pass(c, () -> checks.passed(t, by, now()));
    }

    @Transactional
    public boolean refused(Taken t, By by, CardRefusal why) {
        return hold(t.check()) && refuse(t.check(), why, () -> checks.refused(t, by, why, now()));
    }

    /**
     * Refused like any other for the owner, and the picture is locked away (CardVerdicts.lock), also when he took it away meanwhile.
     * True: locked now.
     */
    @Transactional
    public boolean locked(Taken t, By by, CardRefusal why, WhyLocked lock) {
        PageCheck c = t.check();
        if (hold(c)) {
            refuse(c, why, () -> checks.refused(t, by, why, now()));
        }
        return cards.lock(LockedKind.WORK, t.file(), c.shopId(), c.ownerId(), lock, null, null);
    }

    /** False: decided already, or he chose something else. */
    @Transactional
    public boolean teamPassed(PageCheck c, UUID by) {
        return hold(c) && pass(c, () -> checks.teamPassed(c.id(), by, now())) && decided(c, "YES", by, null);
    }

    @Transactional
    public boolean teamRefused(PageCheck c, UUID by, CardRefusal why) {
        return hold(c) && refuse(c, why, () -> checks.teamRefused(c.id(), by, why, now())) && decided(c, "NO", by, why.name());
    }

    private boolean decided(PageCheck c, String what, UUID by, String note) {
        pages.decided(c.shopId(), new Decision(c.words() ? "WORDS" : "PHOTO", c.words() ? c.id() : c.photo(), what, by, note, now()));
        return true;
    }

    private boolean hold(PageCheck c) {
        appointments.lockSalonCalendar(c.shopId());
        boolean his = memberships.lockOwner(c.shopId(), c.ownerId()) && (c.words() ? c.id().equals(pages.of(c.shopId()).nextCheck())
                : photos.lock(c.photo()).filter(p -> !p.removed() && p.checkId().equals(c.id())).isPresent());
        if (!his) {
            checks.drop(c.id());
        }
        return his;
    }

    private boolean pass(PageCheck c, BooleanSupplier write) {
        if (!write.getAsBoolean()) {
            return false;
        }
        if (!c.words()) {
            photos.on(c.photo());   // no message for each: he sees them on his page
            return true;
        }
        pages.wordsFine(c.shopId(), c.id());
        tell(c, "SALON_PAGE_WORDS_ON", "Your words are on your page", "Customers read them from now on.");
        return true;
    }

    private boolean refuse(PageCheck c, CardRefusal why, BooleanSupplier write) {
        if (!write.getAsBoolean()) {
            return false;
        }
        if (!c.words()) {
            photos.refused(c.photo(), why);
            tell(c, PHOTO_REFUSED, "We couldn't use a photo", "See why, or choose another one.");
            return true;
        }
        pages.wordsRefused(c.shopId(), c.id(), why);
        tell(c, "SALON_PAGE_WORDS_NO", "We couldn't use your words", "Your page stays as it was. See why, and write others.");
        return true;
    }

    private void tell(PageCheck c, String type, String title, String body) {
        notifications.queue(new Notice(c.ownerId(), type, c.id(), now(), title, body, PAGE, Map.of()).in(type, Map.of()));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

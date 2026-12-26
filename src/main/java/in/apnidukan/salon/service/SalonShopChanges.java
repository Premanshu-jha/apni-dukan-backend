package in.apnidukan.salon.service;

import in.apnidukan.common.context.NumberNeeded;
import in.apnidukan.common.context.ShopChangeListener;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.domain.SalonStaff;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.CustomerStore;
import in.apnidukan.salon.repo.SalonAccessStore;
import in.apnidukan.salon.repo.SalonClosingStore;
import in.apnidukan.salon.repo.SalonStaffRepository;
import in.apnidukan.salon.repo.FormerPersonStore;
import in.apnidukan.salon.repo.StaffHistoryStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * What the salon does when its shop changes:
 * <ul>
 *   <li>moved (new address or map pin): pending booking reminders are rewritten with the new place;</li>
 *   <li>suspended by Apni Dukan: upcoming online bookings are cancelled and each customer is told;</li>
 *   <li>its owner left (a hand-over): his answer about the registration goes, the new owner is asked; the salon's own
 *       cards end, and the new owner starts without any;</li>
 *   <li>someone left or was removed: their walk-in access goes, and a barber's sign-in is unlinked (his name,
 *       hours and bookings stay with the salon);</li>
 *   <li>closed by its owner: like a suspension, upcoming online bookings are cancelled and each customer is told,
 *       in the background (SalonClosingJob);</li>
 *   <li>a barber's sign-in invitation accepted: his profile is linked to the new member;</li>
 *   <li>taken over by one of its helpers or barbers: like leaving, without losing the salon's messages.</li>
 * </ul>
 */
@Component
class SalonShopChanges implements ShopChangeListener {

    /** What customers are told; the field team's own reason stays between them and the owner. */
    static final String SUSPENDED_REASON = "The salon isn't taking online bookings for now.";
    /** What customers are told when the owner closes the salon for good. */
    static final String CLOSED_REASON = "The salon has closed.";
    /** The appointment history's note for those cancellations. */
    static final String CLOSED_DETAIL = "salon closed by its owner";
    /** The history's note for a suspension's cancellations. */
    static final String SUSPENDED_DETAIL = "salon suspended by Apni Dukan";

    private final AppointmentStore appointments;
    private final ShopDirectory shops;
    private final SalonNotices notices;
    private final SalonAccessStore access;
    private final SalonStaffRepository staff;
    private final SalonClosingStore closings;
    private final StaffHistoryStore staffHistory;
    private final FormerPersonStore formers;
    private final CustomerStore customers;
    private final in.apnidukan.salon.repo.BirthdayStore birthdays;
    private final in.apnidukan.salon.repo.WalkInWhatsAppStore whatsApp;
    private final in.apnidukan.salon.repo.LoyaltyStore loyalty;
    private final in.apnidukan.salon.repo.SalonRegistrationStore registrations;
    private final in.apnidukan.salon.repo.SalonOwnCardStore cards;
    private final OwnPictures pictures;
    private final SalonPriceGroups priceGroups;
    private final in.apnidukan.salon.repo.PriceGroupStore priceGroupStore;
    private final in.apnidukan.salon.repo.SalonPageStore pages;
    private final in.apnidukan.salon.repo.PageCheckStore pageChecks;
    private final in.apnidukan.salon.repo.PublicNumberStore publicNumbers;
    private final NumberNeeded numberNeeded;
    private final in.apnidukan.salon.repo.PriceAnswerStore priceAnswers;
    private final in.apnidukan.salon.repo.CantFindStore cantFind;
    private final WorkPictures workPictures;
    private final in.apnidukan.salon.repo.WorkPhotoStore workPhotoStore;
    private final Clock clock;
    /** MSG91's STOP/START words and Meta's user ids of a number (the helpdesk module's). */
    private final in.apnidukan.common.context.WhatsAppNumbers numbers;

    SalonShopChanges(AppointmentStore appointments, ShopDirectory shops, SalonNotices notices,
                     SalonAccessStore access, SalonStaffRepository staff, SalonClosingStore closings,
                     StaffHistoryStore staffHistory, FormerPersonStore formers, CustomerStore customers,
                     in.apnidukan.salon.repo.BirthdayStore birthdays,
                     in.apnidukan.salon.repo.WalkInWhatsAppStore whatsApp,
                     in.apnidukan.salon.repo.LoyaltyStore loyalty,
                     in.apnidukan.salon.repo.SalonRegistrationStore registrations,
                     in.apnidukan.salon.repo.SalonOwnCardStore cards, OwnPictures pictures, SalonPriceGroups priceGroups,
                     in.apnidukan.salon.repo.PriceGroupStore priceGroupStore,
                     in.apnidukan.salon.repo.SalonPageStore pages, in.apnidukan.salon.repo.PageCheckStore pageChecks,
                     in.apnidukan.salon.repo.PublicNumberStore publicNumbers, NumberNeeded numberNeeded,
                     in.apnidukan.salon.repo.PriceAnswerStore priceAnswers, in.apnidukan.salon.repo.CantFindStore cantFind,
                     WorkPictures workPictures,
                     in.apnidukan.salon.repo.WorkPhotoStore workPhotoStore, Clock clock,
                     in.apnidukan.common.context.WhatsAppNumbers numbers) {
        this.numbers = numbers;
        this.priceGroups = priceGroups;
        this.priceGroupStore = priceGroupStore;
        this.pages = pages;
        this.pageChecks = pageChecks;
        this.publicNumbers = publicNumbers;
        this.numberNeeded = numberNeeded;
        this.priceAnswers = priceAnswers;
        this.cantFind = cantFind;
        this.workPictures = workPictures;
        this.workPhotoStore = workPhotoStore;
        this.registrations = registrations;
        this.cards = cards;
        this.pictures = pictures;
        this.loyalty = loyalty;
        this.customers = customers;
        this.birthdays = birthdays;
        this.whatsApp = whatsApp;
        this.staffHistory = staffHistory;
        this.formers = formers;
        this.closings = closings;
        this.appointments = appointments;
        this.shops = shops;
        this.notices = notices;
        this.access = access;
        this.staff = staff;
        this.clock = clock;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void approved(UUID shopId) {
        priceGroups.changed(shopId);
        if (numberNeeded.who() == NumberNeeded.Who.NOBODY) {
            publicNumbers.wasLiveBefore(shopId);
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void described(UUID shopId) {
        priceGroups.changed(shopId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void memberLeaving(UUID shopId) {
        appointments.lockSalonCalendar(shopId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void memberRemoved(UUID shopId, UUID userId) {
        access.revokeWalkIns(shopId, userId);
        notices.forgetSalonMessages(userId);
        unlinkBarber(shopId, userId);
        registrations.forgetOwner(shopId, userId);
        cards.forgetOwner(shopId, userId, clock.instant());
        pictures.forgetOwner(shopId, userId);
        publicNumbers.forgetOwner(shopId, userId);
        workPictures.forgetOwner(shopId, userId, clock.instant());
    }

    /**
     * Still in the salon, now as its owner: his messages stay; his walk-in access goes (an owner may add walk-ins
     * anyway). A barber who becomes the owner stays a barber: an owner may cut hair too (his profile keeps its sign-in).
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void becameOwner(UUID shopId, UUID userId) {
        access.revokeWalkIns(shopId, userId);
    }

    /**
     * Everyone but the owner left at once (the salon closed): walk-in access and the salon's messages of all of them in
     * one statement each, and the barbers' sign-ins unlinked (one read for all; each profile saved, at most a few
     * dozen).
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void membersRemoved(UUID shopId, Collection<UUID> userIds) {
        if (userIds.isEmpty()) {
            return;
        }
        access.revokeWalkIns(shopId, userIds);
        notices.forgetSalonMessages(userIds);
        Instant now = clock.instant();
        for (SalonStaff barber : staff.findByShopIdAndUserIdIn(shopId, userIds)) {
            barber.unlinkLogin(now);
            staff.saveAndFlush(barber);
        }
    }

    private void unlinkBarber(UUID shopId, UUID userId) {
        staff.findByUserId(userId).filter(b -> b.getShopId().equals(shopId)).ifPresent(barber -> {
            barber.unlinkLogin(clock.instant());
            staff.saveAndFlush(barber);
            pages.notAWoman(shopId, barber.getId());   // the owner's word for her ends when she leaves
        });
    }

    /**
     * Runs inside the closing's transaction, after the shop's row was locked (and saved CLOSED: no booking can be
     * made from now on): the salon is queued for SalonClosingJob, which cancels every upcoming online booking a slice
     * at a time and tells each customer. A salon with thousands of bookings ahead still closes in one short request.
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void closed(UUID shopId) {
        Instant now = clock.instant();
        closings.queue(shopId, CLOSED_REASON, CLOSED_DETAIL, now.minus(SalonDayService.LATE_ALLOWANCE), now);
    }

    /** The owner is cancelling a barber's sign-in invitation: his profile's lock first (see ShopInvitesService). */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void barberInviteChanging(UUID shopId, UUID staffId) {
        staff.lockByIdAndShopId(staffId, shopId);
    }

    /**
     * Someone is accepting the invitation to sign in as this barber: his profile, locked, must still be switched on
     * and without a sign-in (409 INVITE_GONE otherwise: the owner switched him off or gave him another one).
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void barberJoining(UUID shopId, UUID staffId) {
        boolean open = staff.lockByIdAndShopId(staffId, shopId).filter(b -> b.isActive() && b.getUserId() == null)
                .isPresent();
        if (!open) {
            throw new ApiException(HttpStatus.CONFLICT, "INVITE_GONE", "This invitation isn't open any more.",
                    Map.of("status", "STAFF_CHANGED"));
        }
    }

    /** They joined as this barber: his profile is linked to their sign-in (it is locked since barberJoining). */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void barberJoined(UUID shopId, UUID staffId, UUID userId) {
        SalonStaff barber = staff.lockByIdAndShopId(staffId, shopId).orElseThrow();
        barber.linkLogin(userId, clock.instant());
        staff.saveAndFlush(barber);
        if (pages.ticked(shopId, staffId)) {
            // Ticked before she could sign in
            shops.find(shopId).ifPresent(salon -> notices.shownAsWoman(salon, staffId, userId, clock.instant()));
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void walkInsDecided(UUID shopId, UUID userId, boolean allowed, UUID by) {
        access.revokeWalkIns(shopId, userId);   // first in both cases: what is there now says who gave it, and when
        if (allowed) {
            access.grantWalkIns(shopId, userId, by, clock.instant());
        }
    }

    /**
     * Runs inside the shop change's transaction: if that rolls back, the old reminders stay. Every pending reminder of
     * the salon's bookings still to come is written again with the new place, in one statement (the bookings are never
     * loaded: a busy salon can have thousands ahead).
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void locationChanged(UUID shopId) {
        shops.find(shopId).ifPresent(card -> appointments.rewriteReminders(shopId, clock.instant(),
                SalonDayService.LATE_ALLOWANCE, notices.reminderTexts(card)));
        priceGroups.changed(shopId);   // another city may have other price ranges
    }

    /**
     * Runs inside the suspension's transaction, after the shop's row was locked (and saved SUSPENDED: no booking or
     * move can be made from now on). As for a closing, the salon is queued for SalonClosingJob, which cancels its
     * upcoming online bookings a slice at a time (also those whose customer may still be on the way, held 10 minutes:
     * left open they'd become no-shows) and tells each customer. A big salon's suspension stays one short request.
     * Reinstated before the job is done: the job stops, the bookings not cancelled yet stay.
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void suspended(UUID shopId) {
        Instant now = clock.instant();
        closings.queue(shopId, SUSPENDED_REASON, SUSPENDED_DETAIL, now.minus(SalonDayService.LATE_ALLOWANCE), now);
    }

    /** Work photos said to be nude, faked or of somebody under 18: ours to decide on first, also when the salon closes. */
    @Override
    public java.util.Set<UUID> keptFiles(UUID shopId) {
        return java.util.Set.copyOf(workPhotoStore.filesToDecideOn(shopId));
    }

    /** What a retired salon's staff are called from then on (past bookings still show a person). */
    static final String RETIRED_BARBER = "Staff";

    /**
     * A closed salon's personal data goes (ShopRetirement): every barber, removed ones too, loses his name and photo,
     * here and in the history; the walk-ins' phone numbers typed at the counter are deleted, and the owner's answer about
     * the registration; the salon's own cards end. Returns their names (and which photo each had), the numbers, that
     * answer and the cards' words and links for the salon's locked copy.
     */
    @Override
    public java.util.Map<String, Object> retiring(UUID shopId, Instant now) {
        java.util.List<java.util.Map<String, Object>> barbers = new java.util.ArrayList<>();
        java.util.List<UUID> ids = new java.util.ArrayList<>();
        for (SalonStaff barber : staff.findByShopIdOrderByCreatedAtAscIdAsc(shopId)) {
            ids.add(barber.getId());
            java.util.Map<String, Object> kept = new java.util.LinkedHashMap<>();
            kept.put("id", barber.getId().toString());
            kept.put("name", barber.getName());
            kept.put("photoFileId", barber.getPhotoFileId() == null ? null : barber.getPhotoFileId().toString());
            barbers.add(kept);
            barber.apply(RETIRED_BARBER, barber.isActive(), now);
            barber.setPhoto(null, now);
        }
        staff.flush();   // the photos' columns cleared before the shops module retires the files
        staffHistory.wipe(ids, RETIRED_BARBER);
        formers.wipe(shopId, RETIRED_BARBER);
        // The walk-ins' phone numbers (and their WhatsApp yes): to the locked copy, then deleted
        java.util.List<java.util.Map<String, Object>> walkIns = customers.retireWalkInContacts(shopId);
        // ...and their birthdays (M10)
        java.util.List<java.util.Map<String, Object>> walkInBirthdays = birthdays.retire(shopId);
        birthdays.retireWishes(shopId);   // when each was wished (P2)
        // ...and the come-back rows that hold the numbers; nothing waiting is sent to them any more; and the
        // first-notice records of those numbers that no other salon holds (N4: found from the numbers themselves)
        java.util.Set<String> phones = new java.util.HashSet<>();
        walkIns.forEach(w -> phones.add((String) w.get("phone")));
        walkInBirthdays.forEach(b -> phones.add((String) b.get("phone")));
        whatsApp.retire(shopId, phones, now);
        numbers.forgetIfHeldNowhere(phones);   // MSG91's words and user ids of those no other salon holds
        priceGroupStore.forgetWords(shopId);   // what the owner wrote to us about his price group
        pages.retire(shopId);   // the salon's page, and which of the staff is a woman
        workPictures.closing(shopId, now);
        pageChecks.retire(shopId);
        publicNumbers.retire(shopId);
        priceAnswers.retire(shopId);
        cantFind.retire(shopId);
        workPhotoStore.retire(shopId);   // their files go with the salon's others (retireProfileFiles)
        loyalty.retire(shopId);   // the loyalty rows keyed by those numbers (and by accounts) go too
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        registrations.retire(shopId).ifPresent(r -> {
            java.util.Map<String, Object> kept = new java.util.LinkedHashMap<>();
            kept.put("kind", r.kind().name());
            kept.put("number", r.number());
            kept.put("answeredAt", r.answeredAt().toString());
            out.put("registration", kept);
        });
        java.util.List<java.util.Map<String, Object>> ownCards = cards.retire(shopId, now);
        if (!ownCards.isEmpty()) {
            out.put("cards", ownCards);
        }
        if (!barbers.isEmpty()) {
            out.put("barbers", barbers);
        }
        if (!walkIns.isEmpty()) {
            out.put("walkInPhones", walkIns);
        }
        if (!walkInBirthdays.isEmpty()) {
            out.put("walkInBirthdays", walkInBirthdays);
        }
        return out;
    }
}

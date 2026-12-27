package in.apnidukan.salon.service;

import in.apnidukan.common.privacy.PrivacyVault;

import in.apnidukan.common.context.AccountDeletionListener;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.domain.AppointmentStatus;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.RatingStore;
import in.apnidukan.salon.repo.SalonAccessStore;
import in.apnidukan.salon.repo.SalonStaffRepository;
import in.apnidukan.salon.repo.SalonVersionStore;
import in.apnidukan.salon.repo.StrikeStore;
import in.apnidukan.salon.repo.OfferMessageStore;
import in.apnidukan.salon.repo.SalonSaveStore;
import in.apnidukan.salon.repo.SalonStopStore;
import in.apnidukan.salon.repo.SalonSummaryStore;
import in.apnidukan.salon.repo.VisitFollowUpStore;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.domain.SalonTime;
import org.springframework.http.HttpStatus;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Someone deleted their account (see AccountDeletionListener):
 * <ul>
 *   <li>as a customer: every booking still waiting (CONFIRMED) is cancelled, with no strike, and the salon is
 *       told the time is free;</li>
 *   <li>as a barber with a sign-in: the sign-in is unlinked (his name, hours and history stay for the salon), and customers don't see
 *       "Woman" under her name any more;</li>
 *   <li>any walk-in access goes;</li>
 *   <li>the comments of their ratings go (the stars and tags stay in the salons' totals), and no rating request or
 *       come-back reminder is sent any more;</li>
 *   <li>the salons they saved and those whose messages they stopped go, and which salons' cards they got and opened, and ads they
 *       saw or hid;</li>
 *   <li>what they told us of work photos and of prices they paid goes, their yes to Google's directions, and
 *       that they couldn't find a salon;</li>
 *   <li>their day-summary settings go.</li>
 * </ul>
 * Past bookings and strikes stay as they are.
 *
 * Deleting is refused (409) while online booking is blocked, or when a booking starts within the hour or is in
 * progress: otherwise deleting and signing up again would be a way round a block or a late-cancel strike.
 */
@Component
@Order(10)
class SalonAccountDeletion implements AccountDeletionListener {

    /** Bookings are fetched in pages of this size (a customer holds at most 2 waiting ones). */
    private static final int PAGE = 50;

    private final AppointmentStore appointments;
    private final SalonStaffRepository staff;
    private final in.apnidukan.salon.repo.SalonPageStore pages;
    private final SalonAccessStore access;
    private final ShopMemberships memberships;
    private final SalonNotices notices;
    private final StrikeStore strikes;
    private final SalonVersionStore versions;
    private final RatingStore ratings;
    private final VisitFollowUpStore followUps;
    private final SalonStopStore stops;
    private final SalonSaveStore saves;
    private final CardSendStore cardSends;
    private final in.apnidukan.salon.repo.WorkPhotoStore workPhotos;
    private final in.apnidukan.salon.repo.PriceAnswerStore priceAnswers;
    private final in.apnidukan.salon.repo.DirectionsYesStore directionsYes;
    private final in.apnidukan.salon.repo.CantFindStore cantFind;
    private final OfferMessageStore offerMessages;
    private final SalonSummaryStore summaries;
    private final PrivacyVault vault;
    private final in.apnidukan.salon.repo.BirthdayStore birthdays;

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
            .withZone(SalonTime.ZONE);

    /** The account's number's WhatsApp day count goes with the account. */
    private final in.apnidukan.salon.repo.WalkInWhatsAppStore whatsApp;
    private final in.apnidukan.common.context.UserDirectory users;

    SalonAccountDeletion(AppointmentStore appointments, SalonStaffRepository staff,
                         in.apnidukan.salon.repo.SalonPageStore pages, SalonAccessStore access,
                         ShopMemberships memberships, SalonNotices notices, StrikeStore strikes,
                         SalonVersionStore versions, RatingStore ratings, VisitFollowUpStore followUps,
                         SalonStopStore stops, SalonSaveStore saves, CardSendStore cardSends,
                         in.apnidukan.salon.repo.WorkPhotoStore workPhotos, in.apnidukan.salon.repo.PriceAnswerStore priceAnswers,
                         in.apnidukan.salon.repo.DirectionsYesStore directionsYes,
                         in.apnidukan.salon.repo.CantFindStore cantFind, OfferMessageStore offerMessages,
                         SalonSummaryStore summaries, PrivacyVault vault,
                         in.apnidukan.salon.repo.BirthdayStore birthdays,
                         in.apnidukan.salon.repo.WalkInWhatsAppStore whatsApp,
                         in.apnidukan.common.context.UserDirectory users) {
        this.whatsApp = whatsApp;
        this.users = users;
        this.vault = vault;
        this.birthdays = birthdays;
        this.stops = stops;
        this.saves = saves;
        this.cardSends = cardSends;
        this.workPhotos = workPhotos;
        this.priceAnswers = priceAnswers;
        this.directionsYes = directionsYes;
        this.cantFind = cantFind;
        this.offerMessages = offerMessages;
        this.summaries = summaries;
        this.ratings = ratings;
        this.followUps = followUps;
        this.strikes = strikes;
        this.versions = versions;
        this.appointments = appointments;
        this.staff = staff;
        this.pages = pages;
        this.access = access;
        this.memberships = memberships;
        this.notices = notices;
    }

    @Override
    @Transactional(readOnly = true)
    public void checkCanDelete(UUID userId, Instant now) {
        BookingService.blockedUntil(strikes.since(userId, now.minus(BookingService.STRIKE_WINDOW)
                .minus(BookingService.BLOCK_FOR)), now).ifPresent(until -> {
                    throw new ApiException(HttpStatus.CONFLICT, "BOOKING_BLOCKED",
                            "You can delete your account after your booking pause ends on " + DAY.format(until) + ".",
                            Map.of("until", until.toString()));
                });
        for (Appointment a : appointments.forCustomer(userId, true, now, null, PAGE)) {
            boolean soon = a.status() == AppointmentStatus.CONFIRMED
                    && Duration.between(now, a.startsAt()).compareTo(BookingService.LATE_CANCEL) < 0;
            if (soon || a.status() == AppointmentStatus.IN_SERVICE) {
                throw new ApiException(HttpStatus.CONFLICT, "BOOKING_SOON",
                        "You have a booking starting within the hour or in progress (" + a.bookingNo()
                                + "). Cancel it or wait until it's over, then delete your account.",
                        Map.of("bookingId", a.id().toString()));
            }
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void accountDeleted(UUID userId, Instant now) {
        // The salon's calendar before everything else, as everybody who changes its staff; then the profile is read
        pages.salonOf(userId).ifPresent(appointments::lockSalonCalendar);
        summaries.forget(userId);
        birthdays.deleteUser(userId);   // the birthday goes with the account at once (customer policy keepDelete)
        // Waits for a booking or move of theirs in progress; one waiting behind this sees the account deleted
        // (BookingService checks that after taking the same lock) and is refused
        appointments.lockCustomer(userId);
        // Locks in the order every other writer takes them: their open booking rows, then all their rows (by id: their
        // name goes from the salons' screens, which bumpForCustomer marks by writing the rows again), then, in
        // AuthService, the person's row (see PersonDetailsListener). The salons' counters move at commit (V21)
        appointments.lockOpenForCustomer(userId, now);
        versions.bumpForCustomer(userId);
        checkCanDelete(userId, now);   // again, under the lock: nothing changed since the code was sent
        for (Appointment a : appointments.forCustomer(userId, true, now, null, PAGE)) {
            if (a.status() == AppointmentStatus.CONFIRMED
                    && appointments.close(a.id(), AppointmentStatus.CANCELLED_BY_CUSTOMER, null, now)) {
                appointments.event(a.id(), now, userId, "CANCELLED_BY_CUSTOMER", "account deleted");
                notices.closed(a);
                notices.salonToldOfDeletedAccount(a, now);
            }
        }
        staff.findByUserId(userId).ifPresent(barber -> {
            memberships.removeMember(barber.getShopId(), userId);
            barber.unlinkLogin(now);
            staff.saveAndFlush(barber);
            pages.notAWoman(barber.getShopId(), barber.getId());
        });
        access.revokeAllWalkIns(userId);
        java.util.Map<String, String> comments = ratings.forgetComments(userId);
        if (!comments.isEmpty()) {
            // The locked copy (a year, then erased: DPDP rule 8(3)), by booking
            vault.keep(PrivacyVault.Subject.USER, userId.toString(), "ACCOUNT_DELETED_RATINGS",
                    Map.of("ratingComments", comments), now);
        }
        followUps.forget(userId);
        stops.forget(userId);   // which salons' messages, or only offers, they stopped
        saves.forget(userId);
        cardSends.forget(userId);
        workPhotos.forgetReporter(userId);
        priceAnswers.forgetCustomer(userId);
        directionsYes.forget(userId);
        cantFind.forgetCustomer(userId);
        offerMessages.forget(userId);   // which salons wrote to it this week
        // The number's WhatsApp day count (read before AuthService wipes the phone)
        in.apnidukan.common.context.UserDirectory.Person person = users.find(java.util.List.of(userId)).get(userId);
        if (person != null && person.phone() != null) {
            whatsApp.forgetDayPerson(person.phone(), now);
            whatsApp.forgetInApp(person.phone());   // its in-app come-backs and wishes waiting or done
        }
    }
}

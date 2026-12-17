package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.text.TextCleaner;
import in.apnidukan.common.text.TextCleaner.TextField;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.StrikeStore;
import in.apnidukan.salon.repo.StrikeStore.Strike;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Apni Dukan support (users.admin) helping a customer who says a strike was unfair: see the customer's strikes
 * and whether booking is blocked, and take one back (logged in the booking's history with the reason).
 * Like the shop pages, the admin flag is checked again in the database (404 for anyone else).
 */
@Service
public class SalonSupportService {

    static final TextField REASON = new TextField("reason", 2, 200);

    private final UserDirectory users;
    private final StrikeStore strikes;
    private final AppointmentStore appointments;
    private final ShopDirectory shops;
    private final in.apnidukan.salon.repo.CustomerStore customers;
    private final in.apnidukan.salon.repo.BirthdayStore birthdays;
    private final in.apnidukan.salon.repo.WalkInWhatsAppStore messages;
    private final Clock clock;

    public SalonSupportService(UserDirectory users, StrikeStore strikes, AppointmentStore appointments,
                               ShopDirectory shops, in.apnidukan.salon.repo.CustomerStore customers,
                               in.apnidukan.salon.repo.BirthdayStore birthdays,
                               in.apnidukan.salon.repo.WalkInWhatsAppStore messages, Clock clock) {
        this.customers = customers;
        this.birthdays = birthdays;
        this.messages = messages;
        this.users = users;
        this.strikes = strikes;
        this.appointments = appointments;
        this.shops = shops;
        this.clock = clock;
    }

    /** @param blockedUntil while booking online is blocked for the customer: until when; else null */
    public record CustomerStrikes(UUID customerId, Instant blockedUntil, List<StrikeView> strikes) {

        public CustomerStrikes {
            strikes = List.copyOf(strikes);
        }

        @Override
        public List<StrikeView> strikes() {
            return List.copyOf(strikes);   // already immutable: the same list, no copying
        }
    }

    /** @param salonName the salon of the booking the strike came from */
    public record StrikeView(UUID appointmentId, String bookingNo, String salonName, String kind, Instant struckAt) {
    }

    /** A customer's strikes, by phone. 404 CUSTOMER_NOT_FOUND if nobody has that phone. */
    @Transactional(readOnly = true)
    public CustomerStrikes strikes(UUID adminId, String phone) {
        requireAdmin(adminId);
        UUID customer = users.findByPhone(phone).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "CUSTOMER_NOT_FOUND", "Nobody has an account with this phone."));
        Instant now = clock.instant();
        List<Strike> found = strikes.forCustomer(customer);
        // Every salon named in the list in one query
        Map<UUID, ShopCard> salons = shops.findAll(found.stream().map(Strike::shopId).collect(Collectors.toSet()));
        List<StrikeView> list = found.stream().map(s -> view(s, salons)).toList();
        Optional<Instant> until = BookingService.blockedUntil(list.stream().map(StrikeView::struckAt).toList(), now);
        return new CustomerStrikes(customer, until.orElse(null), list);
    }

    /** Takes back the strike from this booking. 404 STRIKE_NOT_FOUND if it has none. */
    @Transactional
    public void removeStrike(UUID adminId, UUID appointmentId, String reasonInput) {
        requireAdmin(adminId);
        String reason = TextCleaner.clean(REASON, reasonInput);
        if (!strikes.remove(appointmentId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "STRIKE_NOT_FOUND", "This booking has no strike.");
        }
        appointments.event(appointmentId, clock.instant(), adminId, "STRIKE_REMOVED", reason);
    }

    /** What support's delete of one walk-in number took (M11). */
    public record NumberDeleted(int walkIns, boolean birthday) {
    }

    /**
     * M11: a walk-in wrote to us to remove their data: that salon's walk-in rows for the number, its birthday, its
     * come-back rows and waiting WhatsApp messages go. The STOP list stays (their own choice). Support people and
     * super admins (403 SUPPORT_ONLY otherwise); 400 INVALID_PHONE; 404 SHOP_NOT_FOUND.
     */
    @Transactional
    public NumberDeleted deleteWalkInNumber(UUID adminId, UUID shopId, String typed) {
        if (!users.teamRole(adminId).handlesTickets()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPPORT_ONLY", "Only support can do this.");
        }
        String phone = SalonDayService.walkInPhone(typed);
        if (shops.find(shopId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SHOP_NOT_FOUND", "No salon has this id.");
        }
        int rows = customers.deleteNumber(shopId, phone);
        boolean birthday = birthdays.deleteWalkIn(shopId, phone);
        messages.deleteNumber(shopId, phone, clock.instant());
        return new NumberDeleted(rows, birthday);
    }

    private static StrikeView view(Strike s, Map<UUID, ShopCard> salons) {
        ShopCard card = salons.get(s.shopId());
        String salon = card == null ? null : card.name();
        return new StrikeView(s.appointmentId(), s.bookingNo(), salon, s.kind().name(), s.struckAt());
    }

    /** Support is for super admins only (a field agent gets 403 SUPER_ADMIN_ONLY; anyone else 404). */
    private void requireAdmin(UUID userId) {
        TeamRole role = users.teamRole(userId);
        if (!role.onTeam()) {
            throw ApiException.notFound("Page");
        }
        if (role != TeamRole.SUPER_ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPER_ADMIN_ONLY", "Only a super admin can do this.");
        }
    }
}

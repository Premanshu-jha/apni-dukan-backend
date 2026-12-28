package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.notify.LockScreenName;
import in.apnidukan.common.notify.TeamWork;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.BookingAlertStore.Missed;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Tells each support person and super admin, on the admin website, of a booking that reached no phone of the salon: once a booking and
 * again an hour before it while nobody has called ({@link BookingAlerts#rang}), or once for all while many salons are hit
 * ({@link BookingAlerts.Trouble}). Never a number: those are on the page.
 */
@Component
public class BookingAlertTeamWork implements TeamWork {

    static final String MISSED = "TEAM_NOT_REACHED";
    static final String TROUBLE = "TEAM_NOT_SENDING";
    private static final Duration AGAIN = Duration.ofHours(3);
    private static final int MOST = 500;
    private static final String PAGE = "/";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH).withZone(SalonTime.ZONE);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);

    private final BookingAlerts alerts;
    private final ShopDirectory shops;
    private final UserDirectory users;

    BookingAlertTeamWork(BookingAlerts alerts, ShopDirectory shops, UserDirectory users) {
        this.alerts = alerts;
        this.shops = shops;
        this.users = users;
    }

    @Override
    public Set<String> kinds() {
        return Set.of(MISSED, TROUBLE);
    }

    @Override
    public List<Item> waiting(Team team, Instant now) {
        Set<UUID> people = new HashSet<>(users.supportStaff());
        people.addAll(team.superAdmins());
        people.retainAll(team.everyone());
        List<Missed> all = people.isEmpty() ? List.of() : alerts.waiting(now, MOST);
        List<Item> out = new ArrayList<>();
        if (all.isEmpty()) {
            return out;
        }
        BookingAlerts.Trouble trouble = alerts.trouble(now);
        Map<UUID, ShopCard> salons = shops.findAll(all.stream().map(Missed::shopId).collect(Collectors.toSet()));
        for (Missed m : all) {
            Instant rang = BookingAlerts.rang(m, now);
            if (rang == null) {
                continue;
            }
            long mark = rang.toEpochMilli();
            ShopCard s = salons.get(m.shopId());
            String name = LockScreenName.of(s == null ? null : s.name(), 40, "a salon");
            String body = (m.moved() ? "A booking moved to " : "A booking for ") + when(m.startsAt(), now) + " reached no phone there.";
            people.forEach(p -> out.add(new Item(p, MISSED, m.bookingId().toString(), mark, mark - 1, false, "Call " + name + " now",
                    body, PAGE, trouble.covers(m, now))));
        }
        if (trouble.any()) {
            // Its mark is when it was last told: told again once that is 3 hours ago
            people.forEach(p -> out.add(new Item(p, TROUBLE, "all", now.toEpochMilli(), now.minus(AGAIN).toEpochMilli(), false,
                    "Booking alerts don't reach salons", trouble.recent().bookings() + " bookings of " + trouble.recent().salons()
                    + " salons in the last hour. Most likely our side.", PAGE)));
        }
        return out;
    }

    /** "today, 4:30 PM (in 2 hours)". */
    static String when(Instant at, Instant now) {
        LocalDate day = LocalDate.ofInstant(at, SalonTime.ZONE);
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        String date = day.equals(today) ? "today" : day.equals(today.plusDays(1)) ? "tomorrow" : DAY.format(day);
        return date + ", " + TIME.format(at) + " (" + soon(Duration.between(now, at)) + ")";
    }

    private static String soon(Duration left) {
        if (left.toMinutes() < 1) {
            return "now";
        }
        if (left.toHours() < 1) {
            return "in " + left.toMinutes() + (left.toMinutes() == 1 ? " minute" : " minutes");
        }
        return left.toHours() < 48 ? "in " + left.toHours() + (left.toHours() == 1 ? " hour" : " hours") : "in " + left.toDays() + " days";
    }

    @Override
    public Summary summary(String kind, int many) {
        return new Summary("Call salons now", many + " bookings reached no phone.", PAGE);
    }
}

package in.apnidukan.salon.service;

import in.apnidukan.common.context.NumberNeeded;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.notify.LockScreenName;
import in.apnidukan.common.notify.TeamWork;
import in.apnidukan.salon.domain.PhotoReport;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.PublicNumberStore;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Tells each support person and super admin, on the admin website, what of salons' pages waits for a person ("Salon checks").
 * Never who told us something, nor any words.
 *
 * <p>A photo said to be nude, faked or of somebody under 18 has a kind and words of its own, so that it is told apart from the rest, and is
 * told again after 30, 60, 90 and 120 minutes, then every 2 hours, until somebody decided. At night too, for a nude or faked one: the law's two hours have no night. One of
 * somebody under 18 has a day: at night it is told once, when it comes, and again at 8 (an ordinary haircut of a child must not teach anybody
 * to silence the phone).
 */
@Component
public class SalonPageTeamWork implements TeamWork {

    static final String CHECK = "TEAM_PAGE_CHECK";
    static final String NUMBER = "TEAM_NUMBER_TO_CALL";
    static final String PHOTO = "TEAM_PHOTO_REPORTED";
    static final String URGENT = "TEAM_PHOTO_URGENT";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH).withZone(SalonTime.ZONE);
    private static final int NAME = 40;
    /** Far more than there ever are: no flood of reports may push one out. */
    private static final int MOST = 5_000;
    private static final String PAGE = "/salon-checks";

    private final PageCheckStore checks;
    private final PublicNumberStore numbers;
    private final NumberNeeded needed;
    private final WorkPhotoStore photos;
    private final UserDirectory users;

    SalonPageTeamWork(PageCheckStore checks, PublicNumberStore numbers, NumberNeeded needed, WorkPhotoStore photos,
                      UserDirectory users) {
        this.checks = checks;
        this.numbers = numbers;
        this.needed = needed;
        this.photos = photos;
        this.users = users;
    }

    @Override
    public Set<String> kinds() {
        return Set.of(CHECK, NUMBER, PHOTO, URGENT);
    }

    @Override
    public List<Item> waiting(Team team, Instant now) {
        Set<UUID> people = new HashSet<>(users.supportStaff());
        people.addAll(team.superAdmins());
        people.retainAll(team.everyone());
        List<Item> out = new ArrayList<>();
        if (people.isEmpty()) {
            return out;
        }
        for (PageCheckStore.Waiting w : checks.waitingForTeam(SalonPageDesk.LISTED)) {
            add(out, people, CHECK, w.checkId(), w.since(), "A salon's page to decide",
                    LockScreenName.of(w.salonName(), NAME, "A salon") + " waits for a person to look at its page.");
        }
        for (PublicNumberStore.ToCall n : numbers.toCall(needed, 0, SalonPageDesk.LISTED)) {
            add(out, people, NUMBER, n.shopId(), n.since(), "A landline to call",
                    LockScreenName.of(n.salonName(), NAME, "A salon") + " wants customers to call its landline. Call it once.");
        }
        for (WorkPhotoStore.Waiting r : photos.reported(MOST)) {
            String salon = LockScreenName.of(r.salonName(), NAME, "a salon");
            if (r.nude() != null) {
                String by = TIME.format(r.nude().plus(PhotoReport.NUDITY_OR_FAKE.within()));
                boolean late = !now.isBefore(r.nude().plus(PhotoReport.NUDITY_OR_FAKE.within()));
                again(out, people, r.photoId(), r.nude().plus(latestRing(Duration.between(r.nude(), now))), "Nude or faked: " + (late ? "late since " : "decide by ") + by, salon);
            } else if (r.child() != null) {
                again(out, people, r.photoId(), latestByDay(r.child(), now), "Someone under 18 in a photo? Look now", salon);
            } else {
                add(out, people, PHOTO, r.photoId(), r.since(), "A customer told us about a photo", "It is a photo of " + salon
                        + ". Look at it now.");
            }
        }
        return out;
    }

    /** Told once for each time it comes. */
    private static void add(List<Item> out, Set<UUID> people, String kind, UUID item, Instant since, String title, String body) {
        long mark = since.toEpochMilli();
        people.forEach(p -> out.add(new Item(p, kind, item.toString(), mark, mark - 1, false, title, body, PAGE)));
    }

    /** Its mark is the time of its latest ring, so each ring is told once. */
    private static void again(List<Item> out, Set<UUID> people, UUID photo, Instant ring, String title, String salon) {
        long mark = ring.toEpochMilli();
        people.forEach(p -> out.add(new Item(p, URGENT, photo.toString(), mark, mark - 1, false, title, "A photo of " + salon + ". If it may show a "
                + "child in a sexual way, don't open it: lock it.", PAGE)));
    }

    /** How long after it came we last rang: each half an hour in the first two hours, then every 2 hours. */
    static Duration latestRing(Duration waited) {
        long minutes = Math.max(0, waited.toMinutes());
        long every = minutes < 120 ? 30 : 120;
        return Duration.ofMinutes(minutes / every * every);
    }

    static final LocalTime NIGHT = LocalTime.of(22, 0);
    static final LocalTime MORNING = LocalTime.of(8, 0);

    /** When we last rang for one that waits for the day: as {@link #latestRing}, but nothing after 10 PM, and once at 8 what came before. */
    static Instant latestByDay(Instant since, Instant now) {
        ZonedDateTime at = now.atZone(SalonTime.ZONE);
        ZonedDateTime morning = at.with(MORNING);
        if (at.isBefore(morning)) {
            morning = morning.minusDays(1);
        }
        Instant night = morning.with(NIGHT).toInstant();   // the first night after that morning
        Instant until = now.isBefore(night) ? now : night;
        Instant ring = since.isBefore(until) ? since.plus(latestRing(Duration.between(since, until))) : since;
        Instant eight = morning.toInstant();
        return since.isBefore(eight) && ring.isBefore(eight) ? eight : ring;
    }

    @Override
    public Summary summary(String kind, int many) {
        return switch (kind) {
            case NUMBER -> new Summary("Landlines to call", many + " salons wait for our call.", PAGE);
            case URGENT -> new Summary("Nude, faked or a child: decide now", many + " photos. If one may show a child in a sexual way, don't "
                    + "open it: lock it.",
                    PAGE);
            case PHOTO -> new Summary("Customers told us about photos", many + " photos to look at now.", PAGE);
            default -> new Summary("Salons' pages to decide", many + " wait for a person.", PAGE);
        };
    }
}

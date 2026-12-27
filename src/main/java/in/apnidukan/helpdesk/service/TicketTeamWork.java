package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.notify.LockScreenName;
import in.apnidukan.common.notify.TeamWork;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.repo.TicketStore;
import in.apnidukan.helpdesk.repo.TicketStore.Waiting;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The support tickets that wait for someone, for the admin website's notifications: the person wrote and the ticket
 * wasn't opened since, a "Call me back", an acknowledgement or a resolve-by day coming up. Told to whoever holds the
 * ticket, or the super admins while nobody does. Never a word of what was written.
 */
@Component
public class TicketTeamWork implements TeamWork {

    static final String WROTE = "TEAM_TICKET";
    static final String CALL_BACK = "TEAM_CALL_BACK";
    static final String ACKNOWLEDGE = "TEAM_ACKNOWLEDGE";
    static final String DUE = "TEAM_TICKET_DUE";
    /** An acknowledgement still to be sent is told this long before its 24 hours run out. */
    static final Duration BEFORE_ACKNOWLEDGE = Duration.ofHours(4);
    /** And told once more so long before: the last moment to keep the promise. */
    static final Duration LAST_ACKNOWLEDGE = Duration.ofHours(1);
    static final Duration LAST_DUE = Duration.ofHours(4);
    /** Read up to nothing: told only to someone who wasn't told about this ticket at all. */
    private static final long NEVER_TOLD = -1;
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d MMM, h:mm a", Locale.ENGLISH)
            .withZone(INDIA);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH).withZone(INDIA);

    private final TicketStore store;
    private final UserDirectory users;

    public TicketTeamWork(TicketStore store, UserDirectory users) {
        this.store = store;
        this.users = users;
    }

    @Override
    public Set<String> kinds() {
        return Set.of(WROTE, CALL_BACK, ACKNOWLEDGE, DUE);
    }

    @Override
    public List<Item> waiting(Team team, Instant now) {
        List<Waiting> tickets = store.waitingFor(team.everyone(), !team.superAdmins().isEmpty());
        Set<UUID> askers = tickets.stream().map(Waiting::requesterId).filter(Objects::nonNull)
                .collect(Collectors.toCollection(HashSet::new));
        Map<UUID, UserDirectory.Person> people = askers.isEmpty() ? Map.of() : users.find(askers);
        List<Item> out = new ArrayList<>();
        for (Waiting t : tickets) {
            Collection<UUID> to = t.assigneeId() != null ? List.of(t.assigneeId()) : team.superAdmins();
            UserDirectory.Person asker = t.requesterId() == null ? null : people.get(t.requesterId());
            String full = asker != null ? asker.name() : t.requesterName();
            // The whole name is looked at: "Win at example.com" has a harmless first word
            String who = LockScreenName.of(full, Integer.MAX_VALUE, "Someone").equals("Someone") ? "Someone"
                    : LockScreenName.of(TicketService.firstName(full), 30, "Someone");
            for (UUID userId : to) {
                add(out, t, userId, who, now);
            }
        }
        return out;
    }

    private static void add(List<Item> out, Waiting t, UUID userId, String who, Instant now) {
        String label = Ticket.label(t.number());
        String nobody = t.assigneeId() == null ? " Nobody has it yet." : "";
        if (t.callbackBy() != null) {
            out.add(once(userId, CALL_BACK, t, t.callbackAskedAt(), "Call back asked", who + " wants a call by "
                    + TIME.format(t.callbackBy()) + ", ticket " + label + "." + nobody));
        }
        // Asking for the call is told as a call; what they wrote on that ticket afterwards, as a message
        if (t.open() && (t.callbackBy() == null || t.wroteSince())) {
            boolean read = t.lastIn() <= t.seen();
            if (read && t.toRead()) {
                out.add(new Item(userId, WROTE, t.id().toString(), t.lastIn(), NEVER_TOLD, false, "A ticket for you",
                        "Ticket " + label + " was given to you.", url(t)));
            } else {
                out.add(new Item(userId, WROTE, t.id().toString(), t.lastIn(), t.seen(), read, who + " wrote in ticket " + label,
                        nobody.isEmpty() ? "Tap to open it." : "Nobody has it yet. Tap to open it.", url(t)));
            }
        }
        Instant acknowledgeBy = t.dueFrom().plus(TicketService.ACK_WITHIN);
        if (t.notAcknowledged() && !now.isBefore(acknowledgeBy.minus(BEFORE_ACKNOWLEDGE))) {
            boolean last = !now.isBefore(acknowledgeBy.minus(LAST_ACKNOWLEDGE));
            out.add(once(userId, ACKNOWLEDGE, t, since(t, last), last ? "Last call: tell them we have it" : "Tell them we have it", "Ticket " + label
                    + " must be acknowledged by " + TIME.format(acknowledgeBy) + "." + nobody));
        }
        if (!t.noDay() && !now.isBefore(t.dueFrom().plus(Duration.ofDays(TicketService.DUE_SOON_DAYS)))) {
            boolean last = !now.isBefore(t.dueFrom().plus(Duration.ofDays(TicketService.DUE_DAYS)).minus(LAST_DUE));
            out.add(once(userId, DUE, t, since(t, last), last ? "Last call: a ticket is due" : "A ticket is due", "Ticket " + label + " was promised by "
                    + DAY.format(t.dueFrom().plus(Duration.ofDays(TicketService.DUE_DAYS))) + "." + nobody));
        }
    }

    /** The last call has a mark just after the first one's, so that it is told once more. */
    private static Instant since(Waiting t, boolean last) {
        return last ? t.dueFrom().plusMillis(1) : t.dueFrom();
    }

    /** Told once for each time it starts (a ticket opened again starts again). */
    private static Item once(UUID userId, String kind, Waiting t, Instant since, String title, String body) {
        return new Item(userId, kind, t.id().toString(), since.toEpochMilli(), since.toEpochMilli() - 1, false, title,
                body, url(t));
    }

    private static String url(Waiting t) {
        return "/tickets/" + t.id();
    }

    @Override
    public Summary summary(String kind, int many) {
        return switch (kind) {
            case CALL_BACK -> new Summary("Call backs asked", many + " salon owners want a call.", "/tickets/callbacks");
            case ACKNOWLEDGE -> new Summary("Tell them we have it", many + " tickets must be acknowledged soon.",
                    "/tickets");
            case DUE -> new Summary("Tickets are due", many + " tickets are close to the day we promised.", "/tickets");
            default -> new Summary("Support tickets", many + " tickets need you.", "/tickets");
        };
    }
}

package in.apnidukan.common.notify;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What waits for someone on the team, for the notifications on the admin website. Each module that has such work
 * implements it; the notifications module asks all of them every few seconds and tells each person once about each
 * thing until they have read it. Read-only, so nothing is sent or decided inside the change itself.
 */
public interface TeamWork {

    /** The kinds of work this answers for (each a notification type starting TEAM_, at most 30 characters). */
    Set<String> kinds();

    /** Everything of these kinds waiting now for these people. */
    List<Item> waiting(Team team, Instant now);

    /** One notification instead of many, when more than a few things of one kind come at once. */
    Summary summary(String kind, int many);

    /**
     * The people who may be told now: on the team, with a browser that allowed notifications.
     * @param superAdmins those of them who also get what nobody has (an Unassigned ticket, payments)
     */
    record Team(Set<UUID> everyone, Set<UUID> superAdmins) {
        public Team {
            everyone = Set.copyOf(everyone);
            superAdmins = Set.copyOf(superAdmins);
        }
    }

    /**
     * One thing waiting for one person.
     * @param item     its id within the kind
     * @param mark     how far it has got (a ticket's newest message); told again only when this went up and...
     * @param readUpTo ...they had read up to what they were told before
     * @param known    they know already (they have it open): not told, but remembered
     * @param title    no phone, email, or words anyone wrote; at most a first name or the salon's name
     * @param url      the admin website's page to open
     * @param later    it waits, but isn't told now (something else says it for all): told once this is false again
     */
    record Item(UUID userId, String kind, String item, long mark, long readUpTo, boolean known, String title,
                String body, String url, boolean later) {

        public Item(UUID userId, String kind, String item, long mark, long readUpTo, boolean known, String title, String body, String url) {
            this(userId, kind, item, mark, readUpTo, known, title, body, url, false);
        }
    }

    /** See {@link #summary}. */
    record Summary(String title, String body, String url) {
    }
}

package in.apnidukan.common.context;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The salon's own card that went with some in-app messages, for the messages list. Implemented by the salon module. A
 * message says which one is its own at the end of its address ({@link #inUrl}), so the push that opens the app says it
 * too, and an app that doesn't know cards just opens the salon.
 */
public interface MessageCards {

    /** What such an address ends with, before the card's id: after a "?" or a "&". */
    String PARAMETER = "card=";

    Pattern AT_THE_END = Pattern.compile("[?&]" + PARAMETER
            + "([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$");

    /** This person's cards with these ids, in one read; one that isn't theirs, or is gone, is left out. */
    Map<UUID, MessageCard> find(UUID userId, Collection<UUID> ids);

    /** The address with its card. */
    static String inUrl(String url, UUID card) {
        return url + (url.indexOf('?') < 0 ? "?" : "&") + PARAMETER + card;
    }

    /** The card in a message's address; null for none. */
    static UUID ofUrl(String url) {
        if (url == null) {
            return null;
        }
        Matcher m = AT_THE_END.matcher(url);
        return m.find() ? UUID.fromString(m.group(1)) : null;
    }

    /**
     * What the app needs to draw the card.
     * @param kind      NEXT_VISIT or BIRTHDAY
     * @param available false: it is drawn no more (our team took it off, the salon isn't on Clozest now or changed
     *                  hands): then everything about the drawing is null and services empty
     * @param design    the drawing's number, the same in both apps; one an app doesn't know: a safe card
     * @param line      a ready line's code, which the app has in every language; null with words, or for none
     * @param words     the owner's own words as he typed them
     * @param services  the names in the line SERVICES; empty with any other
     * @param photoUrl  the salon's photo in it, a link valid for at least 15 minutes; null: draw it without
     * @param madeWithAi the photo must say "Made with AI"
     */
    record MessageCard(UUID id, String kind, boolean available, Integer design, String line, String words,
                       List<String> services, String photoUrl, boolean madeWithAi, Salon salon) {

        public MessageCard {
            services = List.copyOf(services);
        }
    }

    record Salon(UUID id, String name, String area, String city) {
    }
}

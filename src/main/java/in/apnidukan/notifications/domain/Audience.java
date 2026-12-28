package in.apnidukan.notifications.domain;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Which app is asking for the list. One account can be a customer and a shop owner, and each app shows only its
 * own messages: the customer app those about bookings, the partner app the salon's, the shop's and its subscription's;
 * each its own "Support replied" ones, and both what is about the account itself.
 *
 * Every message is in at least one app's list, so that who has notifications off still finds it there. A new type
 * starts with one of these words or brings its own here: the tests refuse one that is in no list ({@link #placed}).
 */
public enum Audience {
    /** CANT and STRIKE: "I can't find the salon", and a miss that doesn't count any more. */
    CUSTOMER(List.of("BOOKING", "CANT", "STRIKE", "CUSTOMERHELP", "CUSTOMERKIRANA", "ACCOUNT", "EMAIL")),
    /** SUBSCRIPTION and PLAN are money: written for the owner alone (SubscriptionStore.owners). KIRANA: the shop's side. */
    PARTNER(List.of("SALON", "SHOP", "SUBSCRIPTION", "PLAN", "PARTNERHELP", "KIRANA", "ACCOUNT", "EMAIL"));

    /** For our own team, who read them on the admin website: in no app's list, on purpose. */
    private static final Set<String> TEAM_ONLY = Set.of("TEAM", "FIELD");

    /** The first word of the message types this app shows (BOOKING_CONFIRMED → BOOKING). */
    private final List<String> typeGroups;

    Audience(List<String> typeGroups) {
        this.typeGroups = typeGroups;
    }

    public List<String> typeGroups() {
        return typeGroups;
    }

    /** Whether this app's list shows messages of this type. */
    public boolean shows(String type) {
        return typeGroups.contains(group(type));
    }

    /** Whether somebody decided where this type is read: in an app's list, or by our team only. */
    public static boolean placed(String type) {
        return TEAM_ONLY.contains(group(type)) || Arrays.stream(values()).anyMatch(a -> a.shows(type));
    }

    private static String group(String type) {
        return type.split("_", 2)[0];
    }
}

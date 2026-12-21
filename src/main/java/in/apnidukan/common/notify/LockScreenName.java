package in.apnidukan.common.notify;

import java.util.regex.Pattern;

/**
 * A name someone typed, for a notification that shows on a lock screen: cut short, and left out when it holds a link or
 * a long number. Anyone can name a business "Call 98765 43210" or "win.example.com", and a notification from us would pass
 * it on as ours.
 */
public final class LockScreenName {

    /** At least 7 digits, also written apart ("98765 43210", "040-2345678"), in any script. */
    private static final Pattern LONG_NUMBER = Pattern.compile("\\p{Nd}(?:[ ().+-]{0,2}\\p{Nd}){6,}");
    private static final Pattern LINK = Pattern.compile("://|\\bwww\\b|@|\\p{Alnum}\\s?\\.\\s?(?:com|in|co|net|org|info|biz|io|"
            + "app|me|ly|gl|xyz|shop|store|online|site|live|club|top|link|click|page|dev|ai|gg|to|cc|tv|us|uk)\\b|"
            + "\\p{Alnum}\\.\\p{Alnum}+/", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private LockScreenName() {
    }

    /** Whether the text holds something that reads as a link or an address (www, ://, @, a name with .com or .in ...). */
    public static boolean hasLink(String text) {
        return text != null && LINK.matcher(text).find();
    }

    /** The name in at most {@code max} characters ("…" when cut); {@code instead} for none, or one with a link or number. */
    public static String of(String name, int max, String instead) {
        String n = name == null ? "" : name.strip().replaceAll("\\s+", " ");
        if (n.isEmpty() || LINK.matcher(n).find() || LONG_NUMBER.matcher(n).find()) {
            return instead;
        }
        if (n.codePointCount(0, n.length()) <= max) {
            return n;
        }
        return n.substring(0, n.offsetByCodePoints(0, max - 1)).strip() + "…";
    }
}

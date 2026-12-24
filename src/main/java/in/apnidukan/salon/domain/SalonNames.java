package in.apnidukan.salon.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Whether a name read on a picture or in words is this salon's own. We compare it here: the salon's name is never sent to
 * the AI. Generous with spelling (a sign painter's and ours differ), strict with the words that tell two salons apart.
 */
public final class SalonNames {

    /** Words in every other salon's name. */
    private static final Set<String> COMMON = Set.of("salon", "saloon", "salons", "hair", "hairs", "beauty", "parlour",
            "parlor", "parlours", "spa", "unisex", "men", "mens", "women", "womens", "gents", "ladies", "barber", "barbers",
            "shop", "studio", "the", "and", "for", "dresser", "dressers", "cutting", "cut", "care", "center", "centre");
    private static final Pattern NOT_WORD = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern DOUBLED = Pattern.compile("(.)\\1");
    private static final Pattern POSSESSIVE = Pattern.compile("['’]s\\b");

    private SalonNames() {
    }

    /** True also for a "name" that names nobody ("Beauty Parlour"). */
    public static boolean own(String own, CardFacts.Name read) {
        return own(own, read.written()) || own(own, read.english());
    }

    static boolean own(String own, String read) {
        if (read == null || read.isBlank()) {
            return false;
        }
        List<String> theirs = words(read);
        if (theirs.isEmpty()) {
            return true;
        }
        List<String> ours = words(own);
        if (ours.isEmpty()) {   // his salon is called "Hair Studio": only the whole name can be compared
            return joined(own).equals(joined(read));
        }
        if (String.join("", ours).equals(String.join("", theirs))) {   // "New Look", "Newlook"
            return true;
        }
        List<String> left = new ArrayList<>(ours);
        int same = 0;
        for (String word : theirs) {
            for (String mine : left) {
                if (alike(word, mine)) {
                    left.remove(mine);
                    same++;
                    break;
                }
            }
        }
        // More than half of the shorter name: "New Style" isn't "New Look", "Green Trends Kondapur" is "Green Trends"
        return 2 * same > Math.min(ours.size(), theirs.size());
    }

    private static List<String> words(String name) {
        return NOT_WORD.splitAsStream(POSSESSIVE.matcher(name.toLowerCase(Locale.ROOT)).replaceAll(""))
                .filter(w -> !w.isEmpty() && !COMMON.contains(w)).map(SalonNames::plain).toList();
    }

    /** One spelling for those in use side by side: Lakshmi and Laxmi, Shri and Sri, Look and Luk. */
    private static String plain(String word) {
        return DOUBLED.matcher(word.replace("x", "ks").replace("sh", "s").replace("th", "t").replace("dh", "d")
                .replace("ph", "f").replace("w", "v").replace("ee", "i").replace("oo", "u")).replaceAll("$1");
    }

    private static String joined(String name) {
        return NOT_WORD.matcher(name.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    /** The same word, give or take one letter in a word of four or more, two in one of eight. */
    private static boolean alike(String a, String b) {
        int shorter = Math.min(a.length(), b.length());
        int most = shorter < 4 ? 0 : shorter < 8 ? 1 : 2;
        return Math.abs(a.length() - b.length()) <= most && distance(a, b) <= most;
    }

    private static int distance(String a, String b) {
        int[] row = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            row[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int corner = row[0];
            row[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int change = corner + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                corner = row[j];
                row[j] = Math.min(change, Math.min(row[j], row[j - 1]) + 1);
            }
        }
        return row[b.length()];
    }
}

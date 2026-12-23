package in.apnidukan.salon.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A salon's link to its own video, post or page on a social media site.
 *
 * Only the text is looked at: the server never opens a link. Both the site and the kind of page must be on the list
 * below, since most of these sites also have addresses that send people on to any other website (youtube.com/redirect,
 * facebook.com/l.php), and a check of the site's name alone would let those through. What is kept is a new, clean address
 * built from the parts we recognised ({@link #url}), never what was typed.
 *
 * @param url https, at most {@value #MAX} characters
 */
public record SocialLink(Site site, Page page, String url) {

    public static final int MAX = 300;

    /** Which app it opens. Stored by name (salon_cards.link_site). */
    public enum Site {
        YOUTUBE, INSTAGRAM, FACEBOOK, THREADS, X, SNAPCHAT, SHARECHAT, MOJ, PINTEREST, LINKEDIN
    }

    /** Stored by name (salon_cards.link_page). */
    public enum Page {
        VIDEO, POST, PAGE
    }

    /** Why a link can't be used. */
    public enum Refusal {
        NOT_A_LINK,
        NOT_HTTPS,
        /** Another website. */
        NOT_SOCIAL,
        /** It hides where it goes. */
        SHORT_LINK,
        WHATSAPP,
        /** The right site, but not one of the pages people may be sent to. */
        NOT_THIS_PAGE
    }

    /** Exactly one of the two is null. */
    public record Read(SocialLink link, Refusal refusal) {
        static Read no(Refusal why) {
            return new Read(null, why);
        }
    }

    /** The sites, by every address of theirs that is let in; anything else (a subdomain, a look-alike) isn't. */
    private static final Map<String, Site> SITES = Map.ofEntries(
            Map.entry("youtube.com", Site.YOUTUBE), Map.entry("www.youtube.com", Site.YOUTUBE),
            Map.entry("m.youtube.com", Site.YOUTUBE), Map.entry("youtu.be", Site.YOUTUBE),
            Map.entry("instagram.com", Site.INSTAGRAM), Map.entry("www.instagram.com", Site.INSTAGRAM),
            Map.entry("facebook.com", Site.FACEBOOK), Map.entry("www.facebook.com", Site.FACEBOOK),
            Map.entry("m.facebook.com", Site.FACEBOOK), Map.entry("web.facebook.com", Site.FACEBOOK),
            Map.entry("fb.com", Site.FACEBOOK), Map.entry("www.fb.com", Site.FACEBOOK),
            Map.entry("fb.watch", Site.FACEBOOK),
            Map.entry("threads.net", Site.THREADS), Map.entry("www.threads.net", Site.THREADS),
            Map.entry("threads.com", Site.THREADS), Map.entry("www.threads.com", Site.THREADS),
            Map.entry("x.com", Site.X), Map.entry("www.x.com", Site.X), Map.entry("twitter.com", Site.X),
            Map.entry("www.twitter.com", Site.X), Map.entry("mobile.twitter.com", Site.X),
            Map.entry("snapchat.com", Site.SNAPCHAT), Map.entry("www.snapchat.com", Site.SNAPCHAT),
            Map.entry("sharechat.com", Site.SHARECHAT), Map.entry("www.sharechat.com", Site.SHARECHAT),
            Map.entry("mojapp.in", Site.MOJ), Map.entry("www.mojapp.in", Site.MOJ),
            Map.entry("pinterest.com", Site.PINTEREST), Map.entry("www.pinterest.com", Site.PINTEREST),
            Map.entry("in.pinterest.com", Site.PINTEREST),
            Map.entry("linkedin.com", Site.LINKEDIN), Map.entry("www.linkedin.com", Site.LINKEDIN),
            Map.entry("in.linkedin.com", Site.LINKEDIN));

    private static final Set<String> WHATSAPP = Set.of("wa.me", "whatsapp.com", "www.whatsapp.com", "api.whatsapp.com",
            "chat.whatsapp.com", "web.whatsapp.com", "wa.link");

    /** Known addresses that send people on: refused like any other site, but he is told what to do instead. */
    private static final Set<String> SHORTENERS = Set.of("bit.ly", "tinyurl.com", "goo.gl", "t.co", "lnkd.in", "pin.it",
            "is.gd", "cutt.ly", "rb.gy", "ow.ly", "shorturl.at", "instagr.am", "t.snapchat.com", "l.instagram.com",
            "l.facebook.com", "lm.facebook.com", "fb.me", "t.ly", "tiny.cc", "buff.ly");

    /** First words of these sites' addresses that aren't somebody's page. */
    private static final Set<String> NOT_A_NAME = Set.of("about", "accounts", "ads", "ad", "business", "checkpoint",
            "compose", "dialog", "direct", "download", "events", "explore", "feed", "flx", "gaming", "groups", "hashtag",
            "help", "home", "i", "ideas", "intent", "jobs", "legal", "login", "logout", "marketplace", "messages",
            "notifications", "oauth", "offsite", "p", "pages", "people", "photo", "photos", "pin", "plugins", "policies",
            "privacy", "public", "recover", "redirect", "reel", "reels", "reg", "search", "settings", "share", "sharer",
            "signup", "stories", "story", "terms", "today", "tos", "tr", "tv", "watch", "web");

    private static final Pattern TYPED = Pattern.compile("[\\x21-\\x7E]+");
    private static final Pattern SCHEME = Pattern.compile("([A-Za-z][A-Za-z0-9+.-]*)://(.*)");
    private static final Pattern HOST = Pattern.compile("[a-z0-9.-]+");
    /** One part of a path: no %, so nothing is hidden in it. */
    private static final Pattern PART = Pattern.compile("[A-Za-z0-9._@-]+");
    private static final Pattern INSTAGRAM_NAME = Pattern.compile("[A-Za-z0-9_](?:[A-Za-z0-9._]{0,28}[A-Za-z0-9_])?");
    private static final Pattern YOUTUBE_VIDEO = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_-]{5,60}");
    private static final Pattern DIGITS = Pattern.compile("[0-9]{5,25}");

    /** Reads what an owner typed or pasted. */
    public static Read read(String typed) {
        String text = typed == null ? "" : typed.strip();
        if (text.isEmpty() || text.length() > MAX || !TYPED.matcher(text).matches() || text.indexOf('\\') >= 0) {
            return Read.no(Refusal.NOT_A_LINK);
        }
        if (text.startsWith("@") ? INSTAGRAM_NAME.matcher(text.substring(1)).matches()
                : text.indexOf('.') < 0 && INSTAGRAM_NAME.matcher(text).matches()) {
            return instagramPage(text.startsWith("@") ? text.substring(1) : text);
        }
        String rest = text;
        Matcher scheme = SCHEME.matcher(text);
        if (scheme.matches()) {
            String name = scheme.group(1).toLowerCase(Locale.ROOT);
            if (!"https".equals(name)) {
                return Read.no("http".equals(name) ? Refusal.NOT_HTTPS : Refusal.NOT_A_LINK);
            }
            rest = scheme.group(2);
        }
        int hostEnd = end(rest);
        String host = rest.substring(0, hostEnd).toLowerCase(Locale.ROOT);
        // No user name, port, percent sign or closing dot can be in it
        if (!HOST.matcher(host).matches() || host.indexOf('.') < 1 || host.endsWith(".") || host.contains("..")) {
            return Read.no(Refusal.NOT_A_LINK);
        }
        if (WHATSAPP.contains(host)) {
            return Read.no(Refusal.WHATSAPP);
        }
        if (SHORTENERS.contains(host)) {
            return Read.no(Refusal.SHORT_LINK);
        }
        Site site = SITES.get(host);
        if (site == null) {
            return Read.no(Refusal.NOT_SOCIAL);
        }
        String address = rest.substring(hostEnd);
        int hash = address.indexOf('#');
        if (hash >= 0) {
            address = address.substring(0, hash);
        }
        int question = address.indexOf('?');
        List<String> path = parts(question < 0 ? address : address.substring(0, question));
        if (path == null) {
            return Read.no(Refusal.NOT_THIS_PAGE);
        }
        String query = question < 0 ? "" : address.substring(question + 1);
        SocialLink link = switch (site) {
            case YOUTUBE -> "youtu.be".equals(host) ? shortVideo(path) : youtube(path, query);
            case INSTAGRAM -> instagram(path);
            case FACEBOOK -> "fb.watch".equals(host) ? facebookWatch(path) : facebook(path, query);
            case THREADS -> threads(path);
            case X -> x(path);
            case SNAPCHAT -> snapchat(path);
            case SHARECHAT -> shareChat(path);
            case MOJ -> moj(path);
            case PINTEREST -> pinterest(path);
            case LINKEDIN -> linkedIn(path);
        };
        if (link != null) {
            return new Read(link, null);
        }
        // Instagram's own "share" link doesn't show where it goes
        return Read.no(site == Site.INSTAGRAM && !path.isEmpty() && "share".equals(path.get(0)) ? Refusal.SHORT_LINK
                : Refusal.NOT_THIS_PAGE);
    }

    /** Where the name of the site ends. */
    private static int end(String text) {
        int at = 0;
        while (at < text.length() && "/?#".indexOf(text.charAt(at)) < 0) {
            at++;
        }
        return at;
    }

    /** The path's parts; null when one is empty, "." or "..", or has a letter that has no place in one. */
    private static List<String> parts(String path) {
        List<String> out = new ArrayList<>();
        if (path.isEmpty() || "/".equals(path)) {
            return out;
        }
        String inner = path.substring(1, path.endsWith("/") ? path.length() - 1 : path.length());
        for (String part : inner.split("/", -1)) {
            if (!PART.matcher(part).matches() || ".".equals(part) || "..".equals(part)) {
                return null;
            }
            out.add(part);
        }
        return out;
    }

    /** The one value of this word in the query; null when it isn't there, or twice. */
    private static String value(String query, String word) {
        String found = null;
        for (String pair : query.split("&")) {
            if (pair.startsWith(word + "=")) {
                if (found != null) {
                    return null;
                }
                found = pair.substring(word.length() + 1);
            }
        }
        return found;
    }

    private static boolean is(Pattern pattern, String text) {
        return text != null && pattern.matcher(text).matches();
    }

    /** Somebody's page: a name of these letters and length that isn't one of the site's own words. */
    private static boolean name(String text, String letters, int fewest, int most) {
        String lower = text.toLowerCase(Locale.ROOT);
        return text.length() >= fewest && text.length() <= most && text.matches("[" + letters + "]+")
                && !NOT_A_NAME.contains(lower) && !lower.endsWith(".php") && !lower.endsWith(".html");
    }

    /** "@name" with a name of these letters. */
    private static boolean handle(String text, String letters, int most) {
        return text.length() > 1 && text.length() <= most + 1 && text.matches("@[" + letters + "]+");
    }

    private static SocialLink of(Site site, Page page, String url) {
        return url.length() > MAX ? null : new SocialLink(site, page, url);
    }

    private static SocialLink shortVideo(List<String> path) {
        return path.size() == 1 && is(YOUTUBE_VIDEO, path.get(0)) ? youtubeVideo(path.get(0)) : null;
    }

    private static SocialLink youtubeVideo(String id) {
        return of(Site.YOUTUBE, Page.VIDEO, "https://www.youtube.com/watch?v=" + id);
    }

    private static SocialLink youtube(List<String> path, String query) {
        if (path.isEmpty()) {
            return null;
        }
        String first = path.get(0);
        if (path.size() == 1 && "watch".equals(first)) {
            String id = value(query, "v");
            return is(YOUTUBE_VIDEO, id) ? youtubeVideo(id) : null;
        }
        // A channel, also opened on its videos or shorts
        boolean whole = path.size() == 1 || path.size() == 2
                && Set.of("videos", "shorts", "featured", "streams").contains(path.get(1));
        if (handle(first, "A-Za-z0-9._-", 30)) {
            return whole ? of(Site.YOUTUBE, Page.PAGE, "https://www.youtube.com/" + first) : null;
        }
        if (path.size() != 2) {
            return null;
        }
        String second = path.get(1);
        return switch (first) {
            case "shorts" -> is(YOUTUBE_VIDEO, second)
                    ? of(Site.YOUTUBE, Page.VIDEO, "https://www.youtube.com/shorts/" + second) : null;
            case "live" -> is(YOUTUBE_VIDEO, second) ? youtubeVideo(second) : null;
            case "channel" -> second.matches("UC[A-Za-z0-9_-]{22}")
                    ? of(Site.YOUTUBE, Page.PAGE, "https://www.youtube.com/channel/" + second) : null;
            case "c", "user" -> second.matches("[A-Za-z0-9._-]{1,100}")
                    ? of(Site.YOUTUBE, Page.PAGE, "https://www.youtube.com/" + first + "/" + second) : null;
            default -> null;
        };
    }

    private static Read instagramPage(String name) {
        SocialLink page = instagram(List.of(name));
        return page == null ? Read.no(Refusal.NOT_THIS_PAGE) : new Read(page, null);
    }

    private static SocialLink instagram(List<String> path) {
        int n = path.size();
        if (n == 1) {
            String name = path.get(0);
            return is(INSTAGRAM_NAME, name) && name(name, "A-Za-z0-9._", 1, 30)
                    ? of(Site.INSTAGRAM, Page.PAGE, "https://www.instagram.com/" + name + "/") : null;
        }
        // "/reel/CODE", or with whose it is before it
        if (n == 2 || n == 3 && is(INSTAGRAM_NAME, path.get(0)) && name(path.get(0), "A-Za-z0-9._", 1, 30)) {
            String what = path.get(n - 2);
            String code = path.get(n - 1);
            if (!is(CODE, code)) {
                return null;
            }
            return switch (what) {
                case "reel", "reels", "tv" -> of(Site.INSTAGRAM, Page.VIDEO, "https://www.instagram.com/reel/" + code
                        + "/");
                case "p" -> of(Site.INSTAGRAM, Page.POST, "https://www.instagram.com/p/" + code + "/");
                default -> null;
            };
        }
        return null;
    }

    private static SocialLink facebookWatch(List<String> path) {
        return path.size() == 1 && is(CODE, path.get(0))
                ? of(Site.FACEBOOK, Page.VIDEO, "https://fb.watch/" + path.get(0) + "/") : null;
    }

    private static final String FACEBOOK = "https://www.facebook.com/";

    private static SocialLink facebook(List<String> path, String query) {
        int n = path.size();
        if (n == 0) {
            return null;
        }
        String first = path.get(0);
        if (n == 1) {
            if ("profile.php".equals(first)) {
                String id = value(query, "id");
                return is(DIGITS, id) ? of(Site.FACEBOOK, Page.PAGE, FACEBOOK + "profile.php?id=" + id) : null;
            }
            if ("watch".equals(first)) {
                String id = value(query, "v");
                return is(DIGITS, id) ? of(Site.FACEBOOK, Page.VIDEO, FACEBOOK + "watch/?v=" + id) : null;
            }
            return facebookName(first) ? of(Site.FACEBOOK, Page.PAGE, FACEBOOK + first) : null;
        }
        String last = path.get(n - 1);
        if (n == 2) {
            return switch (first) {
                case "reel" -> is(DIGITS, last) ? of(Site.FACEBOOK, Page.VIDEO, FACEBOOK + "reel/" + last) : null;
                // Facebook's own share link hides the page, but never leaves Facebook
                case "share" -> is(CODE, last) ? of(Site.FACEBOOK, Page.PAGE, FACEBOOK + "share/" + last + "/") : null;
                case "p" -> last.matches("[A-Za-z0-9.-]{1,100}-[0-9]{5,25}")
                        ? of(Site.FACEBOOK, Page.PAGE, FACEBOOK + "p/" + last + "/") : null;
                default -> null;
            };
        }
        if (n == 3 && "share".equals(first) && is(CODE, last)) {
            return switch (path.get(1)) {
                case "v", "r" -> of(Site.FACEBOOK, Page.VIDEO, FACEBOOK + "share/" + path.get(1) + "/" + last + "/");
                case "p" -> of(Site.FACEBOOK, Page.POST, FACEBOOK + "share/p/" + last + "/");
                default -> null;
            };
        }
        if (n == 3 && ("people".equals(first) || "pages".equals(first)) && is(DIGITS, last)
                && path.get(1).matches("[A-Za-z0-9.-]{1,100}")) {
            return of(Site.FACEBOOK, Page.PAGE, FACEBOOK + first + "/" + path.get(1) + "/" + last + "/");
        }
        if (!facebookName(first)) {
            return null;
        }
        String what = path.get(1);
        if ("videos".equals(what) && (n == 3 || n == 4) && is(DIGITS, last)) {   // sometimes with its title before it
            return of(Site.FACEBOOK, Page.VIDEO, FACEBOOK + first + "/videos/" + last + "/");
        }
        if ("posts".equals(what) && n == 3 && last.matches("[A-Za-z0-9]{5,120}")) {
            return of(Site.FACEBOOK, Page.POST, FACEBOOK + first + "/posts/" + last);
        }
        return null;
    }

    private static boolean facebookName(String text) {
        return name(text, "A-Za-z0-9.-", 5, 100);
    }

    private static SocialLink threads(List<String> path) {
        if (path.isEmpty() || !handle(path.get(0), "A-Za-z0-9._", 30)) {
            return null;
        }
        String page = "https://www.threads.com/" + path.get(0);
        if (path.size() == 1) {
            return of(Site.THREADS, Page.PAGE, page);
        }
        return path.size() == 3 && "post".equals(path.get(1)) && is(CODE, path.get(2))
                ? of(Site.THREADS, Page.POST, page + "/post/" + path.get(2)) : null;
    }

    private static SocialLink x(List<String> path) {
        if (path.isEmpty() || !name(path.get(0), "A-Za-z0-9_", 1, 15)) {
            return null;
        }
        String page = "https://x.com/" + path.get(0);
        if (path.size() == 1) {
            return of(Site.X, Page.PAGE, page);
        }
        return path.size() == 3 && "status".equals(path.get(1)) && is(DIGITS, path.get(2))
                ? of(Site.X, Page.POST, page + "/status/" + path.get(2)) : null;
    }

    private static SocialLink snapchat(List<String> path) {
        String site = "https://www.snapchat.com/";
        if (path.size() == 1 && handle(path.get(0), "A-Za-z0-9._-", 30)) {
            return of(Site.SNAPCHAT, Page.PAGE, site + path.get(0));
        }
        if (path.size() != 2) {
            return null;
        }
        String last = path.get(1);
        return switch (path.get(0)) {
            case "add" -> last.matches("[A-Za-z0-9._-]{3,30}") ? of(Site.SNAPCHAT, Page.PAGE, site + "add/" + last) : null;
            case "spotlight" -> last.matches("[A-Za-z0-9_-]{5,150}")
                    ? of(Site.SNAPCHAT, Page.VIDEO, site + "spotlight/" + last) : null;
            default -> null;
        };
    }

    private static SocialLink shareChat(List<String> path) {
        if (path.size() != 2) {
            return null;
        }
        String last = path.get(1);
        return switch (path.get(0)) {
            case "profile" -> last.matches("[A-Za-z0-9._-]{1,50}")
                    ? of(Site.SHARECHAT, Page.PAGE, "https://sharechat.com/profile/" + last) : null;
            case "post" -> is(CODE, last) ? of(Site.SHARECHAT, Page.POST, "https://sharechat.com/post/" + last) : null;
            case "video" -> is(CODE, last) ? of(Site.SHARECHAT, Page.VIDEO, "https://sharechat.com/video/" + last) : null;
            default -> null;
        };
    }

    private static SocialLink moj(List<String> path) {
        if (path.isEmpty() || !handle(path.get(0), "A-Za-z0-9._-", 50)) {
            return null;
        }
        String page = "https://mojapp.in/" + path.get(0);
        if (path.size() == 1) {
            return of(Site.MOJ, Page.PAGE, page);
        }
        return path.size() == 3 && "video".equals(path.get(1)) && is(CODE, path.get(2))
                ? of(Site.MOJ, Page.VIDEO, page + "/video/" + path.get(2)) : null;
    }

    private static SocialLink pinterest(List<String> path) {
        String site = "https://www.pinterest.com/";
        if (path.size() == 1) {
            return name(path.get(0), "A-Za-z0-9_-", 3, 30) ? of(Site.PINTEREST, Page.PAGE, site + path.get(0) + "/") : null;
        }
        return path.size() == 2 && "pin".equals(path.get(0)) && is(DIGITS, path.get(1))
                ? of(Site.PINTEREST, Page.POST, site + "pin/" + path.get(1) + "/") : null;
    }

    private static SocialLink linkedIn(List<String> path) {
        if (path.size() != 2) {
            return null;
        }
        String site = "https://www.linkedin.com/";
        String last = path.get(1);
        return switch (path.get(0)) {
            case "in", "company", "showcase" -> last.matches("[A-Za-z0-9-]{2,100}")
                    ? of(Site.LINKEDIN, Page.PAGE, site + path.get(0) + "/" + last + "/") : null;
            case "posts" -> last.matches("[A-Za-z0-9_-]{5,220}") ? of(Site.LINKEDIN, Page.POST, site + "posts/" + last) : null;
            default -> null;
        };
    }
}

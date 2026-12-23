package in.apnidukan.salon.domain;

import in.apnidukan.salon.domain.SocialLink.Page;
import in.apnidukan.salon.domain.SocialLink.Refusal;
import in.apnidukan.salon.domain.SocialLink.Site;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** What an owner pastes, and the clean address kept of it: only known sites, only their videos, posts and pages. */
class SocialLinkTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            youtu.be/k3XvR8mNq2s | YOUTUBE | VIDEO | https://www.youtube.com/watch?v=k3XvR8mNq2s
            https://youtu.be/k3XvR8mNq2s?si=abc&t=3 | YOUTUBE | VIDEO | https://www.youtube.com/watch?v=k3XvR8mNq2s
            https://www.youtube.com/watch?app=desktop&v=k3XvR8mNq2s&list=x#t=1 | YOUTUBE | VIDEO | https://www.youtube.com/watch?v=k3XvR8mNq2s
            https://m.youtube.com/shorts/k3XvR8mNq2s | YOUTUBE | VIDEO | https://www.youtube.com/shorts/k3XvR8mNq2s
            youtube.com/live/k3XvR8mNq2s | YOUTUBE | VIDEO | https://www.youtube.com/watch?v=k3XvR8mNq2s
            HTTPS://WWW.YouTube.com/@NewLook | YOUTUBE | PAGE | https://www.youtube.com/@NewLook
            youtube.com/@new.look/videos | YOUTUBE | PAGE | https://www.youtube.com/@new.look
            youtube.com/channel/UCabcdefghijklmnopqrstuv | YOUTUBE | PAGE | https://www.youtube.com/channel/UCabcdefghijklmnopqrstuv
            @newlook | INSTAGRAM | PAGE | https://www.instagram.com/newlook/
            newlook | INSTAGRAM | PAGE | https://www.instagram.com/newlook/
            @new.look_1 | INSTAGRAM | PAGE | https://www.instagram.com/new.look_1/
            https://www.instagram.com/newlook/?igsh=x | INSTAGRAM | PAGE | https://www.instagram.com/newlook/
            instagram.com/reel/DA7abc_-1/ | INSTAGRAM | VIDEO | https://www.instagram.com/reel/DA7abc_-1/
            instagram.com/newlook/reel/DA7abc | INSTAGRAM | VIDEO | https://www.instagram.com/reel/DA7abc/
            instagram.com/p/DA7abcd | INSTAGRAM | POST | https://www.instagram.com/p/DA7abcd/
            m.facebook.com/newlook | FACEBOOK | PAGE | https://www.facebook.com/newlook
            fb.com/newlook | FACEBOOK | PAGE | https://www.facebook.com/newlook
            facebook.com/profile.php?id=100012345678&sk=about | FACEBOOK | PAGE | https://www.facebook.com/profile.php?id=100012345678
            facebook.com/share/v/1AbCdEf/ | FACEBOOK | VIDEO | https://www.facebook.com/share/v/1AbCdEf/
            facebook.com/share/1AbCdEf | FACEBOOK | PAGE | https://www.facebook.com/share/1AbCdEf/
            fb.watch/abc-12_x/ | FACEBOOK | VIDEO | https://fb.watch/abc-12_x/
            facebook.com/watch/?v=123456789 | FACEBOOK | VIDEO | https://www.facebook.com/watch/?v=123456789
            facebook.com/reel/123456789 | FACEBOOK | VIDEO | https://www.facebook.com/reel/123456789
            facebook.com/newlook/videos/a-title/123456789 | FACEBOOK | VIDEO | https://www.facebook.com/newlook/videos/123456789/
            facebook.com/newlook/posts/pfbid0abcDEF | FACEBOOK | POST | https://www.facebook.com/newlook/posts/pfbid0abcDEF
            threads.net/@newlook | THREADS | PAGE | https://www.threads.com/@newlook
            threads.com/@newlook/post/DAbcd1 | THREADS | POST | https://www.threads.com/@newlook/post/DAbcd1
            twitter.com/newlook | X | PAGE | https://x.com/newlook
            x.com/newlook/status/12345678?s=20 | X | POST | https://x.com/newlook/status/12345678
            snapchat.com/add/newlook | SNAPCHAT | PAGE | https://www.snapchat.com/add/newlook
            sharechat.com/profile/newlook | SHARECHAT | PAGE | https://sharechat.com/profile/newlook
            mojapp.in/@newlook/video/123456 | MOJ | VIDEO | https://mojapp.in/@newlook/video/123456
            in.pinterest.com/newlook | PINTEREST | PAGE | https://www.pinterest.com/newlook/
            linkedin.com/company/new-look | LINKEDIN | PAGE | https://www.linkedin.com/company/new-look/
            """)
    void aKnownPageIsKeptAsACleanAddress(String typed, Site site, Page page, String url) {
        assertThat(SocialLink.read(typed)).isEqualTo(new SocialLink.Read(new SocialLink(site, page, url), null));
        // What we keep reads as itself
        assertThat(SocialLink.read(url).link()).isEqualTo(new SocialLink(site, page, url));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // The site's own ways out to any other site
        "https://www.youtube.com/redirect?q=https://evil.com", "youtube.com/attribution_link?u=/watch",
        "facebook.com/l.php?u=https://evil.com", "facebook.com/sharer/sharer.php?u=x", "facebook.com/sharer.php",
        "facebook.com/flx/warn/?u=https://evil.com", "facebook.com/dialog/feed", "x.com/i/redirect", "x.com/intent/tweet",
        "pinterest.com/offsite/?url=x", "linkedin.com/redir/redirect?url=x", "linkedin.com/safety/go?url=x",
        // Not a page of the salon's
        "https://youtube.com", "https://youtube.com/", "youtube.com/feed/subscriptions", "instagram.com/accounts/login",
        "instagram.com/explore", "@explore", "instagram.com/stories/newlook/123", "facebook.com/groups/12345678",
        "facebook.com/marketplace", "facebook.com/login.php", "x.com/home", "snapchat.com/newlook",
        // Two answers in one, or a path that isn't what it looks like
        "https://youtube.com/watch?v=k3XvR8mNq2s&v=aaaaaaaaaaa", "youtube.com/watch?v=short", "youtube.com/watch",
        "facebook.com/%6c.php", "facebook.com/../l.php", "facebook.com/./newlook", "facebook.com//evil.com",
        "instagram.com/newlook/https:/evil.com", "facebook.com/profile.php?id=1;x", "youtube.com/@"})
    void theRightSiteButNotOneOfItsPages(String typed) {
        assertThat(SocialLink.read(typed).refusal()).isEqualTo(Refusal.NOT_THIS_PAGE);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", " ", "javascript:alert(1)", "javascript://youtube.com/%0aalert(1)", "data:text/html,x", "ftp://youtube.com/@a",
        "intent://youtube.com/@a#Intent;end", "//youtube.com/@newlook", "https:youtube.com/@a", "https:///youtube.com/@a",
        "https://https://youtube.com/@a",
        // Somebody else's site behind the name
        "https://youtube.com@evil.com/@x", "https://user:pw@youtube.com/@newlook", "https://youtube.com\\@evil.com",
        "https://youtube.com%2eevil.com/@a",
        "https://youtube.com:8443/@newlook", "https://youtube.com./@newlook", "https://[::1]/x",
        // Look-alike and hidden letters: a Cyrillic o, a full-width dot, a zero-width space, right-to-left
        "https://y\u043eutube.com/@newlook", "https://youtube\uff0ecom/@a", "https://youtube.com/@new\u200blook",
        "https://youtube.com/\u202e@a", "https://youtube.com/@new look", "https://youtube.com/@a\nhttps://evil.com",
        "@a/b", "@", "@new look"})
    void notALinkAtAll(String typed) {
        assertThat(SocialLink.read(typed).refusal()).isEqualTo(Refusal.NOT_A_LINK);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://youtube.com.evil.com/watch?v=k3XvR8mNq2s", "https://evil.com/youtube.com",
        "https://notyoutube.com/@a", "https://xn--yutube-1ya.com/@a", "newlookcuts.example.com/video", "linktr.ee/newlook",
        "https://1.2.3.4/@a", "https://studio.youtube.com/@a", "https://business.facebook.com/newlook",
        "https://evil.com?youtube.com/@a", "https://evil.com#youtube.com/@a"})
    void anotherWebsite(String typed) {
        assertThat(SocialLink.read(typed).refusal()).isEqualTo(Refusal.NOT_SOCIAL);
    }

    @Test
    void theOtherReasonsHaveTheirOwnNames() {
        assertThat(SocialLink.read("http://youtube.com/@newlook").refusal()).isEqualTo(Refusal.NOT_HTTPS);
        for (String typed : new String[] {"bit.ly/x", "https://lnkd.in/abc", "pin.it/abc", "t.co/abc",
            "https://l.instagram.com/?u=https://evil.com", "instagram.com/share/reel/BAabc", "instagr.am/p/abcde"}) {
            assertThat(SocialLink.read(typed).refusal()).as(typed).isEqualTo(Refusal.SHORT_LINK);
        }
        for (String typed : new String[] {"https://wa.me/919848012345", "chat.whatsapp.com/abc", "api.whatsapp.com/send"}) {
            assertThat(SocialLink.read(typed).refusal()).as(typed).isEqualTo(Refusal.WHATSAPP);
        }
        assertThat(SocialLink.read(null).refusal()).isEqualTo(Refusal.NOT_A_LINK);
        String longest = "https://www.youtube.com/watch?v=k3XvR8mNq2s&x=";
        assertThat(SocialLink.read(longest + "a".repeat(300 - longest.length())).link()).isNotNull();
        assertThat(SocialLink.read(longest + "a".repeat(301 - longest.length())).refusal()).isEqualTo(Refusal.NOT_A_LINK);
    }
}

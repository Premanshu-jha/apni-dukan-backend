package in.apnidukan.notifications.domain;

import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.NoticeTexts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every message is in an app's list (scenarios 74), so that who has notifications off still finds it. A type nobody gave a
 * place fails here when its first word is new, and in every test that queues it (NotificationService, strict).
 */
class AudienceTest {

    /** A message written with its type in place: new Notice(who, "TYPE", or a tell...(..., "TYPE", of the code. */
    private static final Pattern WRITTEN = Pattern.compile(
            "(?:new (?:Notifications\\.)?Notice\\(|\\btell(?:Shop|Customer|Owner|Stopped|)\\()[^;{\"]*?\"([A-Z]+_[A-Z_]+)\"");

    @ParameterizedTest
    @ValueSource(strings = {"BOOKING_CONFIRMED", "BOOKING_LOYALTY_ENDS", "CANT_FIND_NO_ANSWER", "CANT_FIND_ANSWERED", "CANT_FIND_NOT_COUNTED",
        "STRIKE_REMOVED", "CUSTOMERHELP_REPLIED", "CUSTOMERKIRANA_ACCEPTED", "CUSTOMERKIRANA_CANCELLED"})
    void aCustomersMessagesAreInTheCustomerAppsListOnly(String type) {
        assertThat(Audience.CUSTOMER.shows(type)).isTrue();
        assertThat(Audience.PARTNER.shows(type)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SALON_NEW_BOOKING", "SALON_CANT_FIND", "SHOP_APPROVED", "SUBSCRIPTION_ENDING", "SUBSCRIPTION_FAILED",
        "SUBSCRIPTION_FREE_DAYS", "SUBSCRIPTION_HIDDEN", "SUBSCRIPTION_NEW_PLANS", "PLAN_CHANGE_REMIND", "PLAN_CHANGE_DROPPED",
        "PARTNERHELP_REPLIED", "KIRANA_ORDER_NEW", "KIRANA_FSSAI", "KIRANA_PAYOUT_FAILED"})
    void aSalonsAndAShopsAreInThePartnerAppsListOnly(String type) {
        assertThat(Audience.PARTNER.shows(type)).isTrue();
        assertThat(Audience.CUSTOMER.shows(type)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACCOUNT_MOVED", "EMAIL_ADDED"})
    void whatIsAboutTheAccountIsInBoth(String type) {
        assertThat(Audience.values()).allMatch(a -> a.shows(type));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM_TICKET", "FIELD_VISIT_ASSIGNED"})
    void ourTeamsAreInNoAppsListOnPurpose(String type) {
        assertThat(Audience.values()).noneMatch(a -> a.shows(type));
        assertThat(Audience.placed(type)).isTrue();
    }

    @Test
    void aTypeWithAFirstWordNobodyPlacedIsRefused() {
        assertThat(Audience.placed("REFUND_SENT")).isFalse();
        assertThat(Audience.placed("SALONS_NEW")).as("the whole word").isFalse();
    }

    @Test
    void everyMessageTheCodeWritesHasAPlace() throws IOException {
        Set<String> types = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                Matcher m = WRITTEN.matcher(Files.readString(file));
                while (m.find()) {
                    types.add(m.group(1));
                }
            }
        }
        assertThat(types).as("the search still finds them").hasSizeGreaterThan(60)
                .contains("SUBSCRIPTION_FREE_DAYS", "PLAN_CHANGE_REMIND", "STRIKE_REMOVED", "FIELD_VISIT_ASSIGNED", "CUSTOMERKIRANA_OUT");
        assertThat(types).allMatch(Audience::placed);
    }

    @Test
    void everyTranslatedMessageHasAPlace() {
        // HELP_...: the words of CUSTOMERHELP_REPLIED and PARTNERHELP_REPLIED, no type of its own
        Set<String> messages = NoticeTexts.keys(Language.EN).stream().filter(k -> k.matches("[A-Z]+_[A-Z_]+\\.title") && !k.startsWith("HELP_"))
                .collect(Collectors.toSet());
        assertThat(messages).hasSizeGreaterThan(100).allMatch(Audience::placed);
    }
}

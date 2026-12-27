package in.apnidukan.common.notify;

import in.apnidukan.common.notify.Notifications.Day;
import in.apnidukan.common.notify.Notifications.Text;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The backend panel's message words (17 Dec 2026): rupees with Indian grouping, the Monday summary, the leave
 * requests, the subscription's hidden / stopped / pick-a-plan messages and the app birthday wish, as notices/*.properties
 * write them. English is final; the other languages are checked by the language reviewer, and here only for
 * having the same blanks (NoticeTextsTest) and for filling in.
 */
class PanelNoticeTextsTest {

    @Test
    void rupeesAreGroupedTheIndianWay() {
        assertThat(IndianRupees.format(0)).isEqualTo("0");
        assertThat(IndianRupees.format(499)).isEqualTo("499");
        assertThat(IndianRupees.format(999)).isEqualTo("999");
        assertThat(IndianRupees.format(1999)).isEqualTo("1,999");
        assertThat(IndianRupees.format(12450)).isEqualTo("12,450");
        assertThat(IndianRupees.format(100000)).isEqualTo("1,00,000");
        assertThat(IndianRupees.format(1234567)).isEqualTo("12,34,567");
        assertThat(IndianRupees.format(12345678)).isEqualTo("1,23,45,678");
        assertThat(IndianRupees.format(-1999)).isEqualTo("-1,999");
    }

    @Test
    void theMondaySummarySaysOneVisitAndManyVisits() {
        Map<String, Object> values = Map.of("visits", 23, "before", 18, "income", IndianRupees.format(12450),
                "newCustomers", 4);
        assertThat(NoticeTexts.title(Language.EN, Text.of("SALON_WEEK_SUMMARY", values)))
                .contains("Last week: 23 visits");
        assertThat(NoticeTexts.body(Language.EN, Text.of("SALON_WEEK_SUMMARY", values)))
                .contains("The week before: 18. ₹12,450 recorded, 4 new customers.");
        assertThat(NoticeTexts.title(Language.EN, Text.of("SALON_WEEK_SUMMARY_ONE", values)))
                .contains("Last week: 1 visit");
        for (Language l : Language.values()) {
            assertThat(NoticeTexts.body(l, Text.of("SALON_WEEK_SUMMARY_ONE", values))).as(l.code())
                    .hasValueSatisfying(b -> assertThat(b).contains("₹12,450"));
        }
    }

    @Test
    void leaveRequestsSayWhoAndWhatToDo() {
        Object when = Text.of("offer.days", Map.of("from", new Day(LocalDate.of(2026, 12, 24), "d MMM"),
                "to", new Day(LocalDate.of(2026, 12, 26), "d MMM")));
        Text asked = Text.of("SALON_LEAVE_REQUESTED", Map.of("name", "Raju", "when", when));
        assertThat(NoticeTexts.title(Language.EN, asked)).contains("Raju asked for leave");
        assertThat(NoticeTexts.body(Language.EN, asked)).contains("24 Dec – 26 Dec. Open Staff week to answer.");
        Text one = Text.of("x", Map.of("when", new Day(LocalDate.of(2026, 12, 24), "d MMM")));
        assertThat(NoticeTexts.title(Language.EN, Text.of("SALON_LEAVE_DECLINED", one.values())))
                .contains("Your leave request wasn't approved");
        assertThat(NoticeTexts.body(Language.EN, Text.of("SALON_LEAVE_DECLINED", one.values()))).contains("24 Dec");
        assertThat(NoticeTexts.title(Language.EN, Text.of("SALON_LEAVE_CLOSED", one.values())))
                .contains("Leave request closed");
        assertThat(NoticeTexts.body(Language.EN, Text.of("SALON_LEAVE_CLOSED", one.values())))
                .contains("24 Dec. Ask the owner.");
        assertThat(NoticeTexts.title(Language.EN, Text.of("SALON_LEAVE_LAPSED", one.values())))
                .contains("Leave request not answered");
        assertThat(NoticeTexts.body(Language.EN, Text.of("SALON_LEAVE_LAPSED", one.values())))
                .contains("24 Dec. Ask the owner.");
        assertThat(NoticeTexts.title(Language.HI, asked)).hasValueSatisfying(t -> assertThat(t).startsWith("Raju "));
    }

    @Test
    void theSubscriptionsMessagesNameThePlanAndItsPrice() {
        Object day = new Day(LocalDate.of(2026, 12, 10), "d MMM yyyy");
        assertThat(NoticeTexts.body(Language.EN, Text.of("SUBSCRIPTION_HIDDEN", Map.of("plan", "Clozest Pro",
                "price", IndianRupees.format(1999)))))
                .contains("Your salon is hidden on Clozest and takes no new online bookings. Pay for Clozest Pro "
                        + "(₹1,999 a month) in Clozest to show it again. Bookings already made stay.");
        assertThat(NoticeTexts.body(Language.EN, Text.of("SUBSCRIPTION_STOPPED", Map.of("day", day))))
                .contains("AutoPay for your salon has stopped. Your salon stays on Clozest until 10 Dec 2026; open "
                        + "Clozest to pay and keep taking online bookings.");
        Text pick = Text.of("SUBSCRIPTION_ENDING_PICK", Map.of("came", "", "what", Text.of("sub.freeTrial"), "day", day));
        assertThat(NoticeTexts.title(Language.EN, pick)).contains("Your free trial ends on 10 Dec 2026");
        assertThat(NoticeTexts.body(Language.EN, pick)).contains("Pick your plan and set up AutoPay in Clozest so "
                + "customers can keep booking you. Your first payment is on 10 Dec 2026, or on the day you set up "
                + "AutoPay if that's later.");
        // Neha's R4: the plan's own wording says the same
        Text ending = Text.of("SUBSCRIPTION_ENDING", Map.of("came", Text.of("sub.cameMany", Map.of("people", 4)), "what",
                Text.of("sub.freeTrial"), "day", day, "price",
                "Clozest Grow, ₹999 a month"));
        assertThat(NoticeTexts.body(Language.EN, ending)).contains("4 people booked you on Clozest for the first time. Set up AutoPay (Clozest Grow, ₹999 a month) in "
                + "Clozest so customers can keep booking you. Your first payment is on 10 Dec 2026, or on the day you "
                + "set up AutoPay if that's later.");
        // Pooja's M3, and the first-payment day in every language (Lakshmi): filled in, the plan and its price named
        for (String key : List.of("SUBSCRIPTION_FIRST_CHARGE", "SUBSCRIPTION_FIRST_CHARGE_PAID")) {
            Text first = Text.of(key, Map.of("came", Text.of("sub.cameOne"), "day", day, "plan", "Clozest Grow", "price", IndianRupees.format(999)));
            for (Language l : Language.values()) {
                assertThat(NoticeTexts.title(l, first)).as(l.code() + " " + key)
                        .hasValueSatisfying(t -> assertThat(t).contains("AutoPay").contains("2026").doesNotContain("{"));
                assertThat(NoticeTexts.body(l, first)).as(l.code() + " " + key).hasValueSatisfying(b -> assertThat(b)
                        .contains("Clozest Grow").contains("₹999").contains("AutoPay").contains("2026")
                        .doesNotContain("{"));
            }
        }
        assertThat(NoticeTexts.body(Language.EN, Text.of("SUBSCRIPTION_FIRST_CHARGE_PAID", Map.of("day", day, "plan",
                "Clozest Grow", "price", IndianRupees.format(999))))).contains("Your paid month ends on 10 Dec 2026: "
                + "Clozest Grow, ₹999, is taken by AutoPay then. To stop it, open Subscription in the app.");
        for (Language l : Language.values()) {
            assertThat(NoticeTexts.body(l, pick)).as(l.code()).hasValueSatisfying(b -> assertThat(b)
                    .contains("AutoPay").contains("2026").doesNotContain("{"));
            assertThat(NoticeTexts.body(l, ending)).as(l.code()).hasValueSatisfying(b -> assertThat(b)
                    .contains("Clozest Grow, ₹999 a month").contains("2026").contains("4").doesNotContain("{"));
        }
        // Neha's 1b: a trial salon that picked no plan is asked to pick one at the end and once hidden too, with no
        // plan or price named
        Text ended = Text.of("SUBSCRIPTION_ENDED_PICK", Map.of("what", Text.of("sub.freeTrial"), "payBy", day));
        assertThat(NoticeTexts.title(Language.EN, ended)).contains("Your free trial has ended");
        assertThat(NoticeTexts.body(Language.EN, ended)).contains("Pick your plan and pay in Clozest by 10 Dec 2026, "
                + "or customers won't find your salon from the next day.");
        assertThat(NoticeTexts.title(Language.EN, Text.of("SUBSCRIPTION_HIDDEN_PICK")))
                .contains("Customers can't find your salon");
        assertThat(NoticeTexts.body(Language.EN, Text.of("SUBSCRIPTION_HIDDEN_PICK"))).contains("Your salon is hidden "
                + "on Clozest and takes no new online bookings. Pick your plan and pay in Clozest to show it again. "
                + "Bookings already made stay.");
        for (String key : List.of("SUBSCRIPTION_ENDED_PICK", "SUBSCRIPTION_HIDDEN_PICK")) {
            assertThat(NoticeTexts.template(Language.EN, key + ".body").orElseThrow()).as(key)
                    .doesNotContain("Clozest Grow").doesNotContain("Clozest Pro").doesNotContain("₹")
                    .doesNotContain("{plan}").doesNotContain("{price}");
        }
        // And in every language: filled in (the trial's own word, the pay-by day), no plan or price named
        for (Language l : Language.values()) {
            String trialWord = NoticeTexts.template(l, "sub.freeTrial").orElseThrow();
            assertThat(NoticeTexts.title(l, ended)).as(l.code())
                    .hasValueSatisfying(t -> assertThat(t).contains(trialWord).doesNotContain("{"));
            assertThat(NoticeTexts.body(l, ended)).as(l.code()).hasValueSatisfying(b -> assertThat(b)
                    .contains("Clozest").contains("2026").doesNotContain("{"));
            assertThat(NoticeTexts.title(l, Text.of("SUBSCRIPTION_HIDDEN_PICK"))).as(l.code()).isPresent();
            assertThat(NoticeTexts.body(l, Text.of("SUBSCRIPTION_HIDDEN_PICK"))).as(l.code())
                    .hasValueSatisfying(b -> assertThat(b).contains("Clozest").doesNotContain("{"));
            for (String key : List.of("SUBSCRIPTION_ENDED_PICK", "SUBSCRIPTION_HIDDEN_PICK")) {
                assertThat(NoticeTexts.template(l, key + ".body").orElseThrow()).as(l.code() + " " + key)
                        .doesNotContain("Clozest Start").doesNotContain("Clozest Grow").doesNotContain("Clozest Pro")
                        .doesNotContain("₹").doesNotContain("{plan}").doesNotContain("{price}");
            }
        }
        assertThat(NoticeTexts.body(Language.EN, Text.of("SUBSCRIPTION_AUTOPAY_PLAN", Map.of("plan", "Clozest Pro",
                "price", IndianRupees.format(1999)))))
                .contains("Clozest Pro: ₹1,999 will be paid each month by itself, until you stop it.");
    }

    @Test
    void theAccountMovedWarningNamesTheNewNumbersEndAndOurNumberInEveryLanguage() {
        Text moved = Text.of("ACCOUNT_MOVED", Map.of("last4", "4821"));
        assertThat(NoticeTexts.body(Language.EN, moved)).contains("Your Clozest account was moved to a new phone number "
                + "ending 4821. If this wasn't you, contact us at once: +91 63016 47629.");
        for (Language l : Language.values()) {
            assertThat(NoticeTexts.title(l, moved)).as(l.code()).isPresent();
            assertThat(NoticeTexts.body(l, moved)).as(l.code()).hasValueSatisfying(b -> assertThat(b).contains("4821")
                    .contains("Clozest").contains("+91 63016 47629").doesNotContain("{"));
        }
    }

    @Test
    void theEmailAddedWarningNamesTheMaskedEmailAndOurNumberInEveryLanguage() {
        Text added = Text.of("EMAIL_ADDED", Map.of("email", "pr•••@gmail.com"));
        assertThat(NoticeTexts.body(Language.EN, added)).contains("pr•••@gmail.com was added to your Clozest account. If "
                + "this wasn't you, contact us at once: +91 63016 47629.");
        for (Language l : Language.values()) {
            assertThat(NoticeTexts.title(l, added)).as(l.code()).isPresent();
            assertThat(NoticeTexts.body(l, added)).as(l.code()).hasValueSatisfying(b -> assertThat(b)
                    .contains("pr•••@gmail.com").contains("Clozest").contains("+91 63016 47629").doesNotContain("{"));
        }
    }

    @Test
    void comeBacksAgreeInHindiAndMarathiAndAVisitWithoutServicesHasItsOwnWords() {
        Map<String, Object> v = Map.of("services", "Haircut", "ago", Text.of("ago.month"), "salon", "Sharma Hair",
                "line", "");
        Text back = Text.of("BOOKING_COME_BACK", v);
        // "एक महीना हो गए" was wrong: now "एक महीना पहले ... आए थे"
        assertThat(NoticeTexts.body(Language.HI, back)).hasValue(
                "एक महीना पहले आप Sharma Hair में Haircut के लिए आए थे। कुछ ही टैप में अगली बुकिंग करें।");
        assertThat(NoticeTexts.body(Language.MR, back)).hasValueSatisfying(t -> assertThat(t)
                .startsWith("एक महिना आधी तुम्ही Sharma Hair मध्ये Haircut साठी आला होतात.").doesNotContain("झाले"));
        // Telugu: a ZWNJ between a value and its case ending, so a Telugu name never fuses with it
        assertThat(NoticeTexts.body(Language.TE, back)).hasValueSatisfying(t -> assertThat(t)
                .startsWith("Sharma Hair\u200cలో మీ Haircut చేయించుకుని ").doesNotContain(" అయి "));
        // Kannada with the services: the partner app's preview words
        assertThat(NoticeTexts.body(Language.KN, back)).hasValueSatisfying(t -> assertThat(t)
                .startsWith("Sharma Hair ನಲ್ಲಿ ನಿಮ್ಮ Haircut ಮಾಡಿಸಿಕೊಂಡು ").doesNotContain(" ಆಗಿ "));
        Text named = Text.of("BOOKING_COME_BACK", Map.of("services", "Haircut", "ago", Text.of("ago.week"), "salon",
                "అనిత బ్యూటీ పార్లర్", "line", ""));
        assertThat(NoticeTexts.body(Language.TE, named)).hasValueSatisfying(t -> assertThat(t)
                .contains("పార్లర్\u200cలో").doesNotContain("పార్లర్లో"));
        for (String key : NoticeTexts.keys(Language.TE)) {
            // {came} is a whole sentence with its space, never a name
            assertThat(NoticeTexts.template(Language.TE, key).orElse("").replace("{came}", "")).as(key)
                    .doesNotContainPattern("\\}[\\u0C00-\\u0C7F]");
        }
        // No service name to say: te, kn and mr have their own words; hi and ta the same words with "visit"; English
        // as it always said
        Text visit = Text.of("BOOKING_COME_BACK_VISIT", Map.of("services", Text.of("followUp.visit"), "ago",
                Text.of("ago.week"), "salon", "Sharma Hair", "line", ""));
        assertThat(NoticeTexts.body(Language.EN, visit))
                .hasValue("It's been a week since your visit at Sharma Hair. Book your next visit in a few taps.");
        assertThat(NoticeTexts.body(Language.TE, visit)).hasValueSatisfying(t -> assertThat(t)
                .startsWith("మీరు Sharma Hair\u200cకి వచ్చి").doesNotContain("చేయించుకుని"));
        assertThat(NoticeTexts.body(Language.KN, visit)).hasValueSatisfying(t -> assertThat(t)
                .startsWith("ನೀವು Sharma Hair ಗೆ ಬಂದು"));
        assertThat(NoticeTexts.body(Language.MR, visit)).hasValueSatisfying(t -> assertThat(t)
                .contains("Sharma Hair मध्ये आला होतात").doesNotContain("भेट साठी"));
        assertThat(NoticeTexts.body(Language.HI, visit)).hasValueSatisfying(t -> assertThat(t)
                .contains("Sharma Hair में विज़िट के लिए आए थे"));
        assertThat(NoticeTexts.body(Language.TA, visit)).hasValueSatisfying(t -> assertThat(t)
                .startsWith("Sharma Hair-இல் உங்கள் வருகை முடிந்து"));
        // Kannada's birthday title is the word both apps use
        assertThat(NoticeTexts.title(Language.KN, Text.of("BOOKING_BIRTHDAY", Map.of("salon", "S", "line", ""))))
                .hasValue("ಹುಟ್ಟುಹಬ್ಬದ ಶುಭಾಶಯಗಳು!");
    }

    @Test
    void theAppBirthdayWishIsInTheReadersLanguage() {
        Text wish = Text.of("BOOKING_BIRTHDAY", Map.of("salon", "Sharma Hair", "line", ""));
        assertThat(NoticeTexts.title(Language.EN, wish)).contains("Happy birthday!");
        assertThat(NoticeTexts.body(Language.EN, wish)).hasValue("Wishes from Sharma Hair, on Clozest.");
        // With the salon's own line (round 2026-12), after a space, in every language
        Text withLine = Text.of("BOOKING_BIRTHDAY", Map.of("salon", "Sharma Hair", "line", " 20% off your next visit"));
        assertThat(NoticeTexts.body(Language.EN, withLine))
                .hasValue("Wishes from Sharma Hair, on Clozest. 20% off your next visit");
        for (Language l : Language.values()) {
            assertThat(NoticeTexts.body(l, withLine)).as(l.code())
                    .hasValueSatisfying(b -> assertThat(b).contains("Sharma Hair").contains("Clozest")
                            .endsWith(" 20% off your next visit").doesNotContain("{"));
        }
    }

    @Test
    void theApprovalsTrialLineNamesProAndAllThreePricesInEveryLanguage() {
        Text trial = Text.of("SHOP_APPROVED.trialPlan", Map.of("day", new Day(LocalDate.of(2026, 12, 20), "d MMM yyyy"),
                "start", IndianRupees.format(499), "grow", IndianRupees.format(999), "pro", IndianRupees.format(1999)));
        assertThat(NoticeTexts.render(Language.EN, "SHOP_APPROVED.trialPlan", trial.values()))
                .contains(" Your free trial, with everything in Clozest Pro, runs until 20 Dec 2026. Before then, pick "
                        + "your plan in Subscription: Clozest Start ₹499, Clozest Grow ₹999 or Clozest Pro ₹1,999 a "
                        + "month. Nothing to pay now.");
        for (Language l : Language.values()) {
            assertThat(NoticeTexts.render(l, "SHOP_APPROVED.trialPlan", trial.values())).as(l.code())
                    .hasValueSatisfying(t -> assertThat(t).startsWith(" ").contains("Clozest Pro")
                            .contains("₹499").contains("₹999").contains("₹1,999").contains("2026")
                            .doesNotContain("150").doesNotContain("{"));
        }
    }
}

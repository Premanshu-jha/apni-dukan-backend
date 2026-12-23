package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.Language;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The WhatsApp messages' words: languages, the guessed script, the "Got it", signing and WhatsApp's length limit. */
class WhatsAppTextsTest {

    @Test
    void aNumberWithoutAnAccountIsAnsweredInTheScriptItWroteIn() {
        assertThat(WhatsAppTexts.fromScript("मेरी बुकिंग कैंसल हो गई")).isEqualTo(Language.HI);
        assertThat(WhatsAppTexts.fromScript("माझी बुकिंग रद्द झाली")).isEqualTo(Language.HI);   // Marathi: Devanagari
        assertThat(WhatsAppTexts.fromScript("నా బుకింగ్ రద్దు అయింది")).isEqualTo(Language.TE);
        assertThat(WhatsAppTexts.fromScript("என் புக்கிங் ரத்து")).isEqualTo(Language.TA);
        assertThat(WhatsAppTexts.fromScript("ನನ್ನ ಬುಕಿಂಗ್ ರದ್ದಾಗಿದೆ")).isEqualTo(Language.KN);
        assertThat(WhatsAppTexts.fromScript("Mera booking cancel ho gaya")).isEqualTo(Language.EN);   // romanised
        assertThat(WhatsAppTexts.fromScript("")).isEqualTo(Language.EN);
        assertThat(WhatsAppTexts.fromScript(null)).isEqualTo(Language.EN);
    }

    @Test
    void theGotItNamesClozestSaysWeReplyHereQuotesThemAndLinksThePolicy() {
        String en = WhatsAppTexts.ack("CLZ-1043", "My booking  SB12\nwas cancelled", Language.EN);
        assertThat(en).isEqualTo("Clozest Support: we've got your message and opened ticket CLZ-1043. We'll reply here "
                + "on WhatsApp, usually within a working day.\n\nYou wrote: \"My booking SB12 was cancelled\"\n\nTo add "
                + "anything (a photo too), just write in this chat. How we handle your data: https://clozest.in/privacy");
        // A photo without words: no quote
        assertThat(WhatsAppTexts.ack("CLZ-1043", "[A photo couldn't be downloaded]", Language.EN))
                .doesNotContain("You wrote");
        for (Language l : Language.values()) {
            assertThat(WhatsAppTexts.usable(l)).as(l.code()).isEqualTo(l);
            assertThat(WhatsAppTexts.ack("CLZ-1043", "Hello", l)).as(l.code()).contains("Clozest").contains("CLZ-1043")
                    .contains("WhatsApp").contains("\"Hello\"").contains("https://clozest.in/privacy");
            assertThat(WhatsAppTexts.fileLink("bill.pdf", "https://x/y", l)).contains("bill.pdf").contains("https://x/y");
        }
    }

    @Test
    void theGotItQuotesAWholeComplaintAndOneTooLongForWhatsAppAsFarAsItFits() {
        String complaint = "My booking was cancelled twice. ".repeat(110).strip();   // over 3,500 characters
        for (Language l : Language.values()) {
            assertThat(WhatsAppTexts.ack("CLZ-1043", complaint, l)).as(l.code()).contains("\"" + complaint + "\"")
                    .hasSizeLessThanOrEqualTo(WhatsAppTexts.TEXT_MAX);
            // The longest message WhatsApp takes: exactly full, still with how to add more and the policy
            assertThat(WhatsAppTexts.ack("CLZ-1043", "a".repeat(4096), l)).as(l.code()).hasSize(WhatsAppTexts.TEXT_MAX)
                    .contains("a…\"").endsWith(WhatsAppTexts.ack("CLZ-1043", "", l).split("\n\n", -1)[1]);
            for (String start : List.of("", "a")) {   // an emoji on either side of the cut
                String text = WhatsAppTexts.ack("CLZ-1043", start + "😀".repeat(2047), l);
                assertThat(text).as(l.code()).contains("😀…").hasSizeBetween(WhatsAppTexts.TEXT_MAX - 1,
                        WhatsAppTexts.TEXT_MAX);
            }
        }
    }

    @Test
    void aReplyIsSignedWithTheFirstNameAndTheTicketAndSaysHowToReopenWhenResolved() {
        assertThat(WhatsAppTexts.reply("CLZ-1043", "Refunded.", false, "Neha Sharma", Language.EN))
                .containsExactly("Refunded.\n\n— Neha, Clozest Support · CLZ-1043");
        assertThat(WhatsAppTexts.reply("CLZ-1043", "Refunded.", true, null, Language.EN))
                .containsExactly("Refunded.\n\nWe've marked ticket CLZ-1043 as resolved. If you still need help, just "
                        + "write here: within 7 days it opens again, later it starts a new request.\n\n— Clozest "
                        + "Support · CLZ-1043");
        assertThat(WhatsAppTexts.reply("CLZ-1043", "", false, "Neha", Language.EN))
                .containsExactly("— Neha, Clozest Support · CLZ-1043");
    }

    @Test
    void aReplyLongerThanWhatsAppAllowsGoesAsSeveralMessagesInOrderNothingLost() {
        String paragraph = "word ".repeat(300).strip() + "\n";
        String words = paragraph.repeat(6).strip();   // about 9,000 characters
        List<String> parts = WhatsAppTexts.reply("CLZ-1043", words, false, "Neha", Language.HI);
        assertThat(parts).hasSizeGreaterThan(1);
        parts.forEach(p -> assertThat(p).hasSizeLessThanOrEqualTo(WhatsAppTexts.TEXT_MAX));
        assertThat(parts.get(parts.size() - 1)).endsWith("Clozest सपोर्ट · CLZ-1043");
        String joined = String.join(" ", parts.subList(0, parts.size() - 1)) + " "
                + parts.get(parts.size() - 1).substring(0, parts.get(parts.size() - 1).indexOf("\n\n— "));
        assertThat(joined.replaceAll("\\s+", " ")).isEqualTo(words.replaceAll("\\s+", " "));
        // No space at all: cut at the limit, never inside an emoji
        List<String> solid = WhatsAppTexts.reply("CLZ-1043", "😀".repeat(3000), false, "Neha", Language.EN);
        solid.forEach(p -> assertThat(Character.isHighSurrogate(p.charAt(p.length() - 1))).isFalse());
    }

    @Test
    void aLongQuoteIsCutAtEightyCharactersWithoutSplittingAnEmoji() {
        String words = "a".repeat(78) + "😀😀😀";   // 81 code points, 84 chars
        String text = WhatsAppTexts.moved("CLZ-1001", "CLZ-1002", words, java.time.Instant.parse("2026-12-10T06:30:00Z"),
                java.time.Instant.parse("2026-12-25T06:30:00Z"), Language.EN);
        assertThat(text).contains("a".repeat(78) + "😀…").doesNotContain("😀😀");
        assertThat(text.chars().filter(c -> Character.isSurrogate((char) c)).count() % 2).isZero();   // no half emoji
    }
}

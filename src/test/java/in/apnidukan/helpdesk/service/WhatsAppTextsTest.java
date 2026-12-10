package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.Language;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The WhatsApp messages' words: languages, the guessed script, signing and WhatsApp's length limits. */
class WhatsAppTextsTest {

    @Test
    void aNumberWithoutAnAccountIsAnsweredInTheScriptItWroteIn() {
        assertThat(WhatsAppTexts.fromScript("मेरी बुकिंग कैंसल हो गई")).isEqualTo(Language.HI);
        assertThat(WhatsAppTexts.fromScript("నా బుకింగ్ రద్దు అయింది")).isEqualTo(Language.TE);
        assertThat(WhatsAppTexts.fromScript("என் புக்கிங் ரத்து")).isEqualTo(Language.TA);
        assertThat(WhatsAppTexts.fromScript("ನನ್ನ ಬುಕಿಂಗ್ ರದ್ದಾಗಿದೆ")).isEqualTo(Language.KN);
        assertThat(WhatsAppTexts.fromScript("Mera booking cancel ho gaya")).isEqualTo(Language.EN);
        assertThat(WhatsAppTexts.fromScript("")).isEqualTo(Language.EN);
        assertThat(WhatsAppTexts.fromScript(null)).isEqualTo(Language.EN);
    }

    @Test
    void everyLanguageHasEveryWhatsAppText() {
        for (Language l : Language.values()) {
            assertThat(WhatsAppTexts.usable(l)).as(l.code()).isEqualTo(l);
            assertThat(WhatsAppTexts.ack("CLZ-1043", l)).contains("CLZ-1043");
            assertThat(WhatsAppTexts.fileLink("bill.pdf", "https://x/y", l)).contains("bill.pdf").contains("https://x/y");
        }
    }

    @Test
    void aReplyIsSignedWithTheFirstNameAndTheTicketAndSaysHowToReopenWhenResolved() {
        assertThat(WhatsAppTexts.reply("CLZ-1043", "Refunded.", false, "Neha Sharma", Language.EN))
                .isEqualTo("Refunded.\n\n— Neha, Clozest Support · CLZ-1043");
        assertThat(WhatsAppTexts.reply("CLZ-1043", "Refunded.", true, null, Language.EN))
                .isEqualTo("Refunded.\n\nWe've marked ticket CLZ-1043 as resolved. If you still need help, just write "
                        + "here and it will open again.\n\n— Clozest Support · CLZ-1043");
        assertThat(WhatsAppTexts.reply("CLZ-1043", "", false, "Neha", Language.EN))
                .isEqualTo("— Neha, Clozest Support · CLZ-1043");
    }

    @Test
    void aReplyLongerThanWhatsAppAllowsIsCutButKeepsItsSignature() {
        String reply = WhatsAppTexts.reply("CLZ-1043", "a".repeat(5000), false, "Neha", Language.HI);
        assertThat(reply).hasSizeLessThanOrEqualTo(WhatsAppTexts.TEXT_MAX).endsWith("Clozest सपोर्ट · CLZ-1043");
    }
}

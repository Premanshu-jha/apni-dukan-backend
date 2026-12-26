package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.Language;
import in.apnidukan.helpdesk.domain.Ticket;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ticket emails: English byte for byte as they always were; another language for every fixed word, with the
 * "[CLZ-1001]" of the subject, the support person's reply and the quoted messages exactly as they are.
 */
class TicketEmailsTest {

    private static Ticket ticket(String subject) {
        return new Ticket(UUID.randomUUID(), 1001, null, null, subject, null, null, null, null, null, null, null, 0,
                true, null, false, false, null, false, null, null, null);
    }

    @Test
    void nothingInACopyCanBeTapped() {
        assertThat(TicketEmails.unlinked("See https://x.co/a?b=c.d, www.y.in, mailto:me@z.com, bit.ly/1a, 10.0.0.1/x, tel:98480"))
                .isEqualTo("See https[:]//x[.]co/a?b=c[.]d, www[.]y[.]in, mailto[:]me[at]z[.]com, bit[.]ly/1a, 10[.]0[.]0[.]1/x, tel[:]98480");
        assertThat(TicketEmails.unlinked("Paid 3.5 lakh. Then ₹2,000.50 at 5.30. Really")).isEqualTo(
                "Paid 3.5 lakh. Then ₹2,000.50 at 5.30. Really");
        assertThat(TicketEmails.unlinked("వివరాలు.భారత్ చూడండి")).as("a name in another script").contains("[.]");
        assertThat(TicketEmails.unlinked("12.5.x 1.2.3 7.5. a.9.5 .4.5")).isEqualTo("12[.]5[.]x 1[.]2[.]3 7.5. a[.]9[.]5 .4[.]5");
    }

    /** The E-Commerce Rules: a copy of the complaint, not of its start. */
    @Test
    void theAutomaticReplyGivesBackAllWeKeepQuotedAndWithoutLinks() {
        java.time.Instant due = java.time.Instant.parse("2026-11-26T20:00:00Z");
        String line = "It cost 3.5 lakh, see www.x.in\n";
        String all = line.repeat(400).substring(0, InboundEmail.MAX_TEXT - 4) + "\nEnd";
        assertThat(all).hasSize(InboundEmail.MAX_TEXT);
        String reply = TicketEmails.autoBody(ticket("Refund"), due, all, Language.EN);
        assertThat(reply).endsWith("\n> End").doesNotContain("…").doesNotContain("www.x").contains("> It cost 3.5 lakh, see www[.]x[.]in\n");
        assertThat(reply.lines().filter(l -> l.startsWith("> "))).hasSize((int) all.lines().count());
        // The most it can grow to, and an email of dots alone isn't slow (it is made under the helpdesk's lock)
        for (String worst : List.of("@", "\n", "a.", "1.", "://")) {
            String most = worst.repeat(InboundEmail.MAX_TEXT / worst.length());
            assertThat(org.junit.jupiter.api.Assertions.assertTimeout(java.time.Duration.ofSeconds(2),
                    () -> TicketEmails.autoBody(ticket("Refund"), due, most, Language.EN))).hasSizeLessThan(50_000);
        }
        assertThat(TicketEmails.autoBody(ticket("Refund"), due, null, Language.EN)).as("not proven: none of it").doesNotContain(">");
    }

    @Test
    void theManualAcknowledgementNamesTheTicketAndTheDueDayInTheirLanguage() {
        Ticket t = ticket("Refund");
        java.time.Instant due = java.time.Instant.parse("2026-11-26T20:00:00Z");   // 27 Nov in India
        assertThat(TicketEmails.manualAck(t, due, null, Language.EN)).isEqualTo("Clozest Support: we've got your request "
                + "and opened ticket CLZ-1001. We'll resolve it by 27 November 2026. To add anything, reply to this "
                + "email and keep CLZ-1001 in the subject.");
        for (Language l : Language.values()) {
            String text = TicketEmails.manualAck(t, due, null, l);
            assertThat(text).as(l.code()).contains("CLZ-1001").contains("27").contains("2026")
                    .doesNotContain("{");
        }
        assertThat(TicketEmails.manualAck(t, due, null, Language.TE)).contains("నవంబర్");
        assertThat(TicketEmails.manualAck(t, due, null, Language.HI)).contains("नवंबर");
    }

    @Test
    void acknowledgementsGiveBackTheWholeComplaintOurRepliesOnlyItsStart() {
        Ticket t = ticket("Refund");
        java.time.Instant due = java.time.Instant.parse("2026-11-26T20:00:00Z");
        String complaint = "నా జుట్టు\n" + "a".repeat(5_980) + "END";
        String quote = "> నా జుట్టు\n> " + "a".repeat(5_980) + "END";
        for (Language l : Language.values()) {
            assertThat(TicketEmails.ackBody(t, "Asha", complaint, l)).as(l.code()).contains(quote);
            assertThat(TicketEmails.addedBody(t, "Asha", complaint, due, null, l)).as(l.code()).contains(quote);
            assertThat(TicketEmails.movedBody(t, t, "Asha", complaint, due, due, l)).as(l.code()).contains(quote);
            assertThat(TicketEmails.manualAck(t, due, complaint, l)).as(l.code()).endsWith("\n" + quote);
            assertThat(TicketEmails.manualAckCall(t, due, complaint, l)).as(l.code()).endsWith("\n" + quote)
                    .doesNotContain("{");
        }
        assertThat(TicketEmails.manualAckCall(t, due, "Too short.\nWants a refund.", Language.EN)).endsWith(
                "27 November 2026.\n\nWhat we wrote down:\n> Too short.\n> Wants a refund.");
        assertThat(TicketEmails.manualAck(t, due, "Too short.", Language.EN))
                .endsWith("in the subject.\n\nYour message:\n> Too short.");
        assertThat(TicketEmails.replyBody(t, "Asha", "Done.", false, null, complaint, Language.EN))
                .endsWith("a…").hasSizeLessThan(1_300);
        assertThat(TicketEmails.shortened("a".repeat(999) + "😀b")).isEqualTo("a".repeat(999) + "…");
    }

    @Test
    void theAcknowledgementForACallOrALetterNeverSaysToReplyToAnEmail() {
        Ticket t = ticket("Refund");
        java.time.Instant due = java.time.Instant.parse("2026-11-26T20:00:00Z");
        assertThat(TicketEmails.manualAckCall(t, due, null, Language.EN)).isEqualTo("Clozest Support: we've got your "
                + "request and opened ticket CLZ-1001. We'll resolve it by 27 November 2026.");
        for (Language l : Language.values()) {
            String call = TicketEmails.manualAckCall(t, due, null, l);
            assertThat(call).as(l.code()).contains("CLZ-1001").contains("2026").doesNotContain("{");
            // Shorter than the email's: the "reply to this email" sentence is left out
            assertThat(TicketEmails.manualAck(t, due, null, l)).as(l.code()).startsWith(call).isNotEqualTo(call);
        }
    }

    /** Every fixed English sentence the emails have. */
    private static final List<String> ENGLISH = List.of("We've got your request", "Our support team",
            "Your message:", "To add anything", "Clozest Support", "We've marked ticket", "Reply to this email",
            "You wrote:", "Your request", "We sent", "Hi");

    @Test
    void englishIsWhatItAlwaysWas() {
        Ticket t = ticket("Payout");
        assertThat(TicketEmails.ackSubject(t, Language.EN)).isEqualTo("[CLZ-1001] We've got your request");
        assertThat(TicketEmails.ackBody(t, "Asha Rao", "Line one\nline two", Language.EN)).isEqualTo("Hi Asha,\n\n"
                + "We've got your request to Clozest support and created ticket CLZ-1001. Our support team will get "
                + "back to you as soon as we can, usually within a working day.\n\n"
                + "Your message:\n> Line one\n> line two\n\n"
                + "To add anything (a photo or screenshot too), just reply to this email (keep CLZ-1001 in the "
                + "subject).\n\nClozest Support");
        assertThat(TicketEmails.ackBody(t, null, null, Language.EN)).startsWith("Hi,\n\nWe've got")
                .doesNotContain("Your message");
        assertThat(TicketEmails.replySubject(t, Language.EN)).isEqualTo("Re: [CLZ-1001] Payout");
        assertThat(TicketEmails.replySubject(ticket("(no subject)"), Language.EN))
                .isEqualTo("Re: [CLZ-1001] Your request");
        assertThat(TicketEmails.replyBody(t, "Asha", "Done.", true, "Neha Singh", "Where is it?", Language.EN))
                .isEqualTo("Hi Asha,\n\nDone.\n\nWe've marked ticket CLZ-1001 as resolved. If you still need help, "
                        + "just reply to this email and it will open again.\n\nNeha, Clozest Support\n\n"
                        + "You wrote:\n> Where is it?");
        assertThat(TicketEmails.replyBody(t, null, "Done.", false, null, null, Language.EN))
                .isEqualTo("Hi,\n\nDone.\n\nReply to this email if you have anything to add.\n\nClozest Support");
        assertThat(TicketEmails.filesNote(1, Language.EN)).isEqualTo("(We sent 1 file with this reply. See them in "
                + "the Clozest app: Need help, then My requests.)");
        assertThat(TicketEmails.filesNote(3, Language.EN)).startsWith("(We sent 3 files with this reply.");
        // The older calls are English
        assertThat(TicketEmails.ackBody(t, "Asha", "x")).isEqualTo(TicketEmails.ackBody(t, "Asha", "x", Language.EN));
        assertThat(TicketEmails.replySubject(t)).isEqualTo(TicketEmails.replySubject(t, Language.EN));
    }

    @Test
    void everyOtherLanguageKeepsTheNumberTheReplyAndTheQuotesAndHasNoEnglishWords() {
        Ticket t = ticket("(no subject)");
        for (Language l : Language.values()) {
            if (l == Language.EN) {
                continue;
            }
            String subject = TicketEmails.ackSubject(t, l);
            assertThat(subject).as(l.code()).startsWith("[CLZ-1001] ");
            assertThat(TicketEmails.replySubject(t, l)).as(l.code()).startsWith("Re: [CLZ-1001] ");
            String ack = TicketEmails.ackBody(t, "Asha Rao", "My refund?", l);
            String reply = TicketEmails.replyBody(t, "Asha Rao", "We have refunded it.\nSorry!", true, "Neha Singh",
                    "My refund?", l);
            String files = TicketEmails.filesNote(2, l);
            assertThat(ack).as(l.code()).contains("Asha").doesNotContain("Rao").contains("CLZ-1001")
                    .contains("\n> My refund?\n\n");
            assertThat(reply).as(l.code()).contains("\n\nWe have refunded it.\nSorry!\n\n").contains("Neha, Clozest ")
                    .contains("CLZ-1001").endsWith("\n> My refund?").doesNotContain("Singh");
            assertThat(files).as(l.code()).contains("2").contains("Clozest");
            for (String english : ENGLISH) {
                assertThat(subject + ack + TicketEmails.replySubject(t, l) + files).as(l.code())
                        .doesNotContain(english);
                assertThat(reply.replace("We have refunded it.", "")).as(l.code()).doesNotContain(english);
            }
        }
    }

    @Test
    void noLanguageIsEnglish() {
        Ticket t = ticket("Payout");
        assertThat(TicketEmails.usable(null)).isEqualTo(Language.EN);
        assertThat(TicketEmails.ackBody(t, "Asha", null, null)).isEqualTo(TicketEmails.ackBody(t, "Asha", null));
        assertThat(TicketEmails.replyBody(t, "Asha", "x", false, null, null, null))
                .isEqualTo(TicketEmails.replyBody(t, "Asha", "x", false, null, null));
        for (Language l : Language.values()) {
            assertThat(TicketEmails.usable(l)).isEqualTo(l);   // every language has every text
        }
    }
}

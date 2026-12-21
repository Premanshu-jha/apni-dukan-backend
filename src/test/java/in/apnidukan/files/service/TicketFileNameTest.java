package in.apnidukan.files.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The names files are kept, shown and downloaded under. */
class TicketFileNameTest {

    @Test
    void charactersThatHideOrTurnTheNameAreLeftOut() {
        // Shown as "billexe.jpg" while it is an .exe
        assertThat(TicketFileService.cleanName("bill\u202Egpj.exe")).isEqualTo("billgpj.exe");
        assertThat(TicketFileService.cleanName("a\u2066b\u2069\u200Fc\u200B.pdf")).isEqualTo("abc.pdf");
        assertThat(TicketFileService.cleanName("two\nlines\u2028.pdf")).isEqualTo("twolines.pdf");
        assertThat(TicketFileService.cleanName("\u202E")).isNull();
    }

    @Test
    void ordinaryNamesStayAsTheyAre() {
        assertThat(TicketFileService.cleanName("C:\\photos\\bill 12.pdf")).isEqualTo("bill 12.pdf");
        assertThat(TicketFileService.cleanName("बिल.pdf")).isEqualTo("बिल.pdf");
        assertThat(TicketFileService.cleanName("రసీదు.pdf")).isEqualTo("రసీదు.pdf");
    }
}

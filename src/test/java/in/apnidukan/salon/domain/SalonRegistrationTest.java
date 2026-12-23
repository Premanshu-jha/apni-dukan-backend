package in.apnidukan.salon.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** The form of each registration number, and the line each answer gives customers. */
class SalonRegistrationTest {

    @ParameterizedTest
    @CsvSource({
            "GST, 27AAPFU0939F1ZV, 27AAPFU0939F1ZV",
            "GST, ' 27 aapfu0939f 1zv ', 27AAPFU0939F1ZV",
            "UDYAM, UDYAM-TS-02-0012345, UDYAM-TS-02-0012345",
            "UDYAM, udyam ts 02 0012345, UDYAM-TS-02-0012345",
            "UDYAM, UDYAM–TS–02–0012345, UDYAM-TS-02-0012345",
            "COMPANY, U74999TG2026PTC123456, U74999TG2026PTC123456",
            "COMPANY, u74999tg2026ptc123456, U74999TG2026PTC123456",
            "COMPANY, L17110MH1973PLC019786, L17110MH1973PLC019786",
            "COMPANY, aab 1234, AAB-1234",
            "COMPANY, AAB-1234, AAB-1234"})
    void aNumberIsKeptAsItIsWrittenOnThePaper(RegistrationKind kind, String typed, String kept) {
        assertThat(SalonRegistration.number(kind, typed)).contains(kept);
    }

    @ParameterizedTest
    @CsvSource({
            "GST, 27AAPFU0939F1ZW",           // the check character is wrong
            "GST, 40AAPFU0939F1ZV",           // no such state
            "GST, 27AAPFU0939F1Z",
            "GST, UDYAM-TS-02-0012345",       // another paper's number
            "UDYAM, UDYAM-TS-02-001234",
            "UDYAM, UDYAM-T5-02-0012345",
            "UDYAM, UAN-TS-02-0012345",
            "UDYAM, 27AAPFU0939F1ZV",
            "COMPANY, U74999TG2026PTC12345",
            "COMPANY, X74999TG2026PTC123456",
            "COMPANY, U74999TG1726PTC123456", // no company is that old
            "COMPANY, AAB-12345",
            "COMPANY, 27AAPFU0939F1ZV",
            "TRADE_LICENCE, 27AAPFU0939F1ZV", // no number is asked for
            "NOT_SURE, 27AAPFU0939F1ZV"})
    void anythingElseIsRefused(RegistrationKind kind, String typed) {
        assertThat(SalonRegistration.number(kind, typed)).isEmpty();
        assertThat(SalonRegistration.number(kind, null)).isEmpty();
        assertThat(SalonRegistration.number(kind, " - ")).isEmpty();
    }

    @Test
    void theLineNamesThePaperAndNeverSaysRegistered() {
        assertThat(RegistrationKind.NOT_SURE.shown()).isEqualTo(RegistrationKind.Shown.NOT_TOLD);
        assertThat(RegistrationKind.NONE.shown()).isEqualTo(RegistrationKind.Shown.NONE_GIVEN);
        for (RegistrationKind.Shown s : RegistrationKind.Shown.values()) {
            assertThat(s.name()).doesNotContain("REGISTERED");
        }
        for (RegistrationKind k : new RegistrationKind[] {RegistrationKind.GST, RegistrationKind.UDYAM,
                RegistrationKind.COMPANY, RegistrationKind.TRADE_LICENCE, RegistrationKind.SHOP_REGISTRATION}) {
            assertThat(k.shown().name()).isEqualTo(k.name());
        }
    }

    @Test
    void theNumberIsNotInItsText() {
        assertThat(new SalonRegistration(RegistrationKind.GST, "27AAPFU0939F1ZV", Instant.EPOCH, null).toString())
                .isEqualTo("SalonRegistration[GST]");
    }
}

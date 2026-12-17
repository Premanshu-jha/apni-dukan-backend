package in.apnidukan.salon.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The name a wish may carry (Nikhil's F2): letters and spaces only. */
class BirthdayJobTest {

    @Test
    void aWishCarriesLettersAndSpacesOnlyInAnyScript() {
        assertThat(BirthdayJob.templateName("Venu")).isEqualTo("Venu");
        assertThat(BirthdayJob.templateName("  Venu   Gopal ")).isEqualTo("Venu Gopal");
        assertThat(BirthdayJob.templateName("Venu 98480 12345")).isEqualTo("Venu");
        assertThat(BirthdayJob.templateName("win.example.com/pay")).isEqualTo("win example com pay");
        assertThat(BirthdayJob.templateName("వేణు")).isEqualTo("వేణు");
        assertThat(BirthdayJob.templateName("राजेश कुमार")).isEqualTo("राजेश कुमार");
        assertThat(BirthdayJob.templateName("1234")).isNull();
        assertThat(BirthdayJob.templateName(null)).isNull();
        assertThat(BirthdayJob.templateName("a".repeat(40))).hasSize(BirthdayJob.NAME_MAX);
    }
}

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

    @Test
    void aLongNameIsCutBetweenLettersAsTheyAreReadNeverInsideOneOrAConjunct() {
        // Sneha's L4: 30 letters as a reader counts them (grapheme clusters), not 30 UTF-16 characters
        assertThat(BirthdayJob.templateName("రా".repeat(40))).isEqualTo("రా".repeat(30));
        // A vowel sign stays with its consonant: the 30th letter is "కి", kept whole
        assertThat(BirthdayJob.templateName("a".repeat(29) + "కి" + "b")).isEqualTo("a".repeat(29) + "కి");
        // A conjunct is never split (క్ష in Telugu, क्ष in Hindi): the cut moves back before it, no dangling virama
        assertThat(BirthdayJob.templateName("ల".repeat(29) + "క్ష" + "మి")).isEqualTo("ల".repeat(29));
        assertThat(BirthdayJob.templateName("क".repeat(29) + "क्ष")).isEqualTo("क".repeat(29));
        // The zero-width non-joiner Telugu typing puts inside a word stays (not a space); one on its own goes
        assertThat(BirthdayJob.templateName("విజిట్\u200Cలు")).isEqualTo("విజిట్\u200Cలు");
        assertThat(BirthdayJob.templateName("\u200C Ravi \u200D")).isEqualTo("Ravi");
    }
}

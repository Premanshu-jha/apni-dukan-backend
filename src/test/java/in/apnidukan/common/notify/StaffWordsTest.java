package in.apnidukan.common.notify;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The server's messages say "staff", the person's name or "someone", never "barber", in every language (the apps
 * changed their words the same way). Keys and blanks such as {barber} keep their names.
 */
class StaffWordsTest {

    private static final Pattern BARBER = Pattern.compile("(?i)barber|बार्बर|బార్బర్|பார்பர்|ಬಾರ್ಬರ್");

    @Test
    void noMessageInAnyLanguageSaysBarber() throws IOException {
        for (Language language : Language.values()) {
            Properties texts = load(language);
            assertThat(texts).isNotEmpty();
            texts.forEach((key, value) -> assertThat(value.toString().replaceAll("\\{[a-zA-Z]+}", ""))
                    .as(language.code() + " " + key).doesNotContainPattern(BARBER));
        }
    }

    /** The sentences written in the code (errors, histories): a text ending with a full stop, not in a comment or log. */
    @Test
    void noSentenceInTheCodeSaysBarber() throws IOException {
        Pattern sentence = Pattern.compile("\"[A-Z][^\"]*\\bbarbers?\\b[^\"]*[.!?]\"");
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(
                java.nio.file.Path.of("src/main/java"))) {
            for (java.nio.file.Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                for (String line : java.nio.file.Files.readAllLines(file)) {
                    String code = line.strip();
                    if (!code.startsWith("*") && !code.startsWith("/") && !code.startsWith("log.")) {
                        assertThat(sentence.matcher(code).find()).as(file + ": " + code).isFalse();
                    }
                }
            }
        }
    }

    @Test
    void someoneWithoutANameAndTheStaffRoleHaveTheirOwnWords() throws IOException {
        Map<Language, String> roles = Map.of(Language.EN, "staff", Language.HI, "स्टाफ़", Language.TE, "స్టాఫ్",
                Language.TA, "ஸ்டாஃப்", Language.KN, "ಸ್ಟಾಫ್", Language.MR, "स्टाफ");
        for (Language language : Language.values()) {
            Properties texts = load(language);
            assertThat(texts.getProperty("role.barber")).isEqualTo(roles.get(language));
            assertThat(texts.getProperty("who.barber")).contains(language == Language.EN ? "someone" : roles.get(language));
        }
    }

    private static Properties load(Language language) throws IOException {
        Properties texts = new Properties();
        try (Reader in = new InputStreamReader(Objects.requireNonNull(StaffWordsTest.class
                .getResourceAsStream("/notices/" + language.code() + ".properties")), StandardCharsets.UTF_8)) {
            texts.load(in);
        }
        return texts;
    }
}

package in.apnidukan.auth.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Nikhil's last Lows: the email-added message's masked address. */
class MaskDotsTest {

    @Test
    void aLongLocalPartShowsTwoLettersAndTheDomainAShortOneOneLetterAndTheDomainMaskedToo() {
        assertThat(AuthService.maskDots("pritam@gmail.com")).isEqualTo("pr•••@gmail.com");
        assertThat(AuthService.maskDots("abcd@gmail.com")).isEqualTo("ab•••@gmail.com");
        assertThat(AuthService.maskDots("abc@gmail.com")).isEqualTo("a•••@g•••.com");
        assertThat(AuthService.maskDots("a@x.co.in")).isEqualTo("a•••@x•••.co.in");
        assertThat(AuthService.maskDots("ab@localhost")).isEqualTo("a•••@l•••");
    }
}

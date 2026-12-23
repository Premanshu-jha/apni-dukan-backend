package in.apnidukan.shops.domain;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class LinkCodeTest {

    @Test
    void sevenLettersAndDigitsWithoutLookAlikesAndNeverTheSame() {
        assertThat(LinkCode.LETTERS).hasSize(32).doesNotContain("0", "o", "1", "l");
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String code = LinkCode.random();
            assertThat(code).matches("[2-9a-km-np-z]{7}");
            seen.add(code);
        }
        assertThat(seen).hasSize(1000);
    }
}

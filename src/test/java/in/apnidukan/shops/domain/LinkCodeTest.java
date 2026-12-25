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

    @Test
    void neverDigitsOnly() {
        // The first seven picks are digits, the next seven end in a letter
        int[] picks = {0, 1, 2, 3, 4, 5, 6, 7, 7, 7, 7, 7, 7, 8};
        int[] at = {0};
        java.util.random.RandomGenerator scripted = new java.util.random.RandomGenerator() {
            @Override
            public long nextLong() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int nextInt(int bound) {
                return picks[at[0]++];
            }
        };
        assertThat(LinkCode.random(scripted)).isEqualTo("999999a");
    }
}

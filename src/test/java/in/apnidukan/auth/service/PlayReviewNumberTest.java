package in.apnidukan.auth.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** G1: the Play review number's settings are checked when the server starts. */
class PlayReviewNumberTest {

    private static PlayReviewNumber with(String phone, String code) {
        return new PlayReviewNumber(phone, code, null, null, null, null);
    }

    @Test
    void offUnlessBothAreSetAndThenOnlyForThatNumber() {
        PlayReviewNumber off = with("", "");
        assertThat(off.isReviewPhone("9848099999")).isFalse();
        assertThat(off.isReviewPhone(null)).isFalse();
        PlayReviewNumber on = with("+91 98480 99999", "482915");
        assertThat(on.isReviewPhone("9848099999")).isTrue();   // stored as accounts store phones
        assertThat(on.isReviewPhone("9848099998")).isFalse();
    }

    @Test
    void aNumberARealAccountHasStopsTheServerAndATestAccountsDoesNot() {
        // N6: checked once the database is ready (afterSingletonsInstantiated), not in the constructor
        org.springframework.jdbc.core.JdbcTemplate jdbc = org.mockito.Mockito.mock(
                org.springframework.jdbc.core.JdbcTemplate.class);
        PlayReviewNumber on = new PlayReviewNumber("9848099999", "482915", null, jdbc, null, null);
        org.mockito.Mockito.when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("NOT test_account"),
                org.mockito.ArgumentMatchers.eq(Boolean.class), org.mockito.ArgumentMatchers.eq("9848099999")))
                .thenReturn(true);
        assertThatThrownBy(on::afterSingletonsInstantiated).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PLAY_REVIEW_PHONE is the phone number of a real Clozest account");
        org.mockito.Mockito.when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("NOT test_account"),
                org.mockito.ArgumentMatchers.eq(Boolean.class), org.mockito.ArgumentMatchers.eq("9848099999")))
                .thenReturn(false);
        on.afterSingletonsInstantiated();   // only test accounts (the reviewer's own) or none: starts
        with("", "").afterSingletonsInstantiated();   // off: nothing to check (no database needed)
    }

    @Test
    void oneWithoutTheOtherAWrongNumberOrAnEasyCodeStopsTheServer() {
        assertThatThrownBy(() -> with("9848099999", "")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("together");
        assertThatThrownBy(() -> with("", "482915")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> with("12345", "482915")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PLAY_REVIEW_PHONE");
        for (String easy : new String[] {"111111", "000000", "123456", "654321", "48291", "4829155", "48a915"}) {
            assertThatThrownBy(() -> with("9848099999", easy)).as(easy).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("PLAY_REVIEW_CODE");
        }
    }
}

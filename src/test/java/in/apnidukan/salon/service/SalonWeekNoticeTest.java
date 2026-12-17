package in.apnidukan.salon.service;

import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.NoticeTexts;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.salon.repo.SalonSummaryStore;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The Monday summary's words: one visit or many, the rupees with Indian grouping. */
class SalonWeekNoticeTest {

    private static final Instant NOW = Instant.parse("2026-12-21T02:31:00Z");

    @Test
    void manyVisits() {
        Notice n = SalonDaySummaryJob.weekNotice(UUID.randomUUID(), new SalonSummaryStore.Week(23, 18, 1_245_000, 4),
                NOW);
        assertThat(n.title()).isEqualTo("Last week: 23 visits");
        assertThat(n.body()).isEqualTo("The week before: 18. ₹12,450 recorded, 4 new customers.");
        assertThat(n.text().key()).isEqualTo("SALON_WEEK_SUMMARY");
        Map<String, Object> values = new HashMap<>(n.text().values());   // Map<String, ?>: copied to compare
        assertThat(values).containsEntry("income", "12,450").containsEntry("visits", 23);
        assertThat(n.url()).isEqualTo("/salon/dashboard");
    }

    @Test
    void oneVisit() {
        Notice n = SalonDaySummaryJob.weekNotice(UUID.randomUUID(), new SalonSummaryStore.Week(1, 0, 15_000, 2), NOW);
        assertThat(n.title()).isEqualTo("Last week: 1 visit");
        assertThat(n.body()).isEqualTo("The week before: 0. ₹150 recorded, 2 new customers.");
        assertThat(n.text().key()).isEqualTo("SALON_WEEK_SUMMARY_ONE");
    }

    @Test
    void oneNewCustomer() {
        Notice many = SalonDaySummaryJob.weekNotice(UUID.randomUUID(), new SalonSummaryStore.Week(5, 3, 60_000, 1),
                NOW);
        assertThat(many.body()).isEqualTo("The week before: 3. ₹600 recorded, 1 new customer.");
        assertThat(many.text().key()).isEqualTo("SALON_WEEK_SUMMARY_NEWONE");
        Notice both = SalonDaySummaryJob.weekNotice(UUID.randomUUID(), new SalonSummaryStore.Week(1, 0, 15_000, 1),
                NOW);
        assertThat(both.title()).isEqualTo("Last week: 1 visit");
        assertThat(both.body()).isEqualTo("The week before: 0. ₹150 recorded, 1 new customer.");
        assertThat(both.text().key()).isEqualTo("SALON_WEEK_SUMMARY_ONE_NEWONE");
        // Every language has both, and English says exactly what the code wrote
        for (Notice n : java.util.List.of(many, both)) {
            for (Language l : Language.values()) {
                assertThat(NoticeTexts.body(l, n.text())).as(l.code() + " " + n.text().key()).isPresent();
            }
            assertThat(NoticeTexts.title(Language.EN, n.text())).contains(n.title());
            assertThat(NoticeTexts.body(Language.EN, n.text())).contains(n.body());
        }
    }
}

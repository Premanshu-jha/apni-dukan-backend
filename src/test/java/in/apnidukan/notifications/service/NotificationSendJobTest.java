package in.apnidukan.notifications.service;

import in.apnidukan.notifications.domain.Channel;
import in.apnidukan.notifications.domain.NotificationJob;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationSendJobTest {

    @Test
    void anOfferLivesUntilNineInTheEveningAtMostAndIsSentFromNineToNine() {
        java.time.Instant midnight = java.time.Instant.parse("2026-12-15T18:30:00Z");   // 16 Dec, 0:00 in India
        java.util.function.Function<String, java.time.Instant> at = t -> midnight.plusSeconds(
                java.time.LocalTime.parse(t).toSecondOfDay());
        assertThat(NotificationSendJob.ttl("BOOKING_OFFER", at.apply("09:00"))).isEqualTo(java.time.Duration.ofHours(6));
        assertThat(NotificationSendJob.ttl("BOOKING_OFFER", at.apply("20:30"))).isEqualTo(java.time.Duration.ofMinutes(30));
        assertThat(NotificationSendJob.ttl("BOOKING_OFFER", at.apply("21:30"))).isZero();
        assertThat(NotificationSendJob.ttl("BOOKING_REMINDER", at.apply("20:30"))).isEqualTo(java.time.Duration.ofHours(6));
        for (String open : List.of("09:00", "12:00", "20:59:59")) {
            assertThat(NotificationSendJob.offerHours(at.apply(open))).as(open).isTrue();
        }
        for (String shut : List.of("00:00", "08:59:59", "21:00", "23:59")) {
            assertThat(NotificationSendJob.offerHours(at.apply(shut))).as(shut).isFalse();
        }
    }

    @Test
    void sendsAreLimitedPerPushServiceHost() {
        assertThat(NotificationSendJob.hostOf("https://fcm.googleapis.com/fcm/send/abc")).isEqualTo("fcm.googleapis.com");
        assertThat(NotificationSendJob.hostOf("https://web.push.apple.com/QGd")).isEqualTo("web.push.apple.com");
        assertThat(NotificationSendJob.hostOf("not a url")).isEqualTo("push");
    }

    @Test
    void aClaimTakesOnlyWhatFitsBeforeTheDeadline() {
        assertThat(NotificationSendJob.claimSize(500, 8, 180_000, 1000)).isEqualTo(500);
        assertThat(NotificationSendJob.claimSize(500, 8, 180_000, 5000)).isEqualTo(230);
        assertThat(NotificationSendJob.claimSize(500, 8, 1000, 60_000)).isEqualTo(8);
    }

    @Test
    void salonMessagesAreForStaffBookingMessagesForCustomers() {
        assertThat(NotificationSendJob.isStaffMessage(job("SALON_NEW_BOOKING"))).isTrue();
        assertThat(NotificationSendJob.isStaffMessage(job("SHOP_APPROVED"))).isTrue();
        assertThat(NotificationSendJob.isStaffMessage(job("BOOKING_CANCELLED_BY_SALON"))).isFalse();
    }

    @Test
    void messagesAboutBookingsGoBeforeSalonsOffers() {
        NotificationJob offer = job("BOOKING_OFFER");
        NotificationJob second = job("BOOKING_OFFER");
        NotificationJob confirmed = job("BOOKING_CONFIRMED");
        NotificationJob salons = job("SALON_NEW_BOOKING");
        assertThat(NotificationSendJob.offersLast(List.of(offer, confirmed, second, salons)))
                .containsExactly(confirmed, salons, offer, second);
        NotificationJob ends = job("BOOKING_LOYALTY_ENDS");
        assertThat(NotificationSendJob.offersLast(List.of(ends, confirmed))).containsExactly(confirmed, ends);
    }

    @Test
    void aRewardsLastDayThatMissedItsHoursGoesAtTenInTheMorning() {
        java.time.Instant ten = java.time.Instant.parse("2026-12-18T04:30:00Z");
        assertThat(NotificationSendJob.morning(ten.minusSeconds(7 * 3600))).as("3 AM").isEqualTo(ten);
        assertThat(NotificationSendJob.morning(ten.minusSeconds(12 * 3600))).as("10 PM").isEqualTo(ten);
    }

    private static NotificationJob job(String type) {
        return new NotificationJob(UUID.randomUUID(), UUID.randomUUID(), Channel.SMS, type, "t", "b", null,
                Map.of(), 1);
    }
}

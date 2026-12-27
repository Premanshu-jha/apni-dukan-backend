package in.apnidukan.salon;

import in.apnidukan.common.notify.TextMessages;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.notifications.service.NotificationSendJob;
import in.apnidukan.support.CapturingSenders;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Redis of its own, really stopped and started again (F1 of Siddharth's load test, 27 Dec 2026): nobody waits for it, what may go on
 * without it goes on, what may not answers 503 at once, nothing is sent twice, and a moment's break is noticed by nobody.
 */
class RedisOutageIntegrationTest extends SalonPageTestBase {

    private static final int PORT = freePort();
    /** The same port after a restart, as Redis Cloud's address stays. */
    private static final GenericContainer<?> REDIS = started();
    private static final List<String> TEXTED = new CopyOnWriteArrayList<>();
    private static volatile Runnable afterTexting = () -> {
    };

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static GenericContainer<?> started() {
        GenericContainer<?> r = new GenericContainer<>("redis:7-alpine").withCommand("redis-server", "--save", "", "--appendonly", "no")
                .withExposedPorts(6379).waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\s", 1)
                        .withStartupTimeout(Duration.ofMinutes(2)));
        r.setPortBindings(List.of(PORT + ":6379"));
        r.start();
        return r;
    }

    @TestConfiguration
    static class Texts {
        @Bean
        @Primary
        TextMessages texts() {
            return (phone, template, variables) -> {
                TEXTED.add(phone);
                afterTexting.run();
                return true;
            };
        }
    }

    @DynamicPropertySource
    static void ownRedis(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.url", () -> "redis://" + REDIS.getHost() + ":" + PORT);
        registry.add("app.directions.google-key", () -> "fake-routes-key");
        registry.add("app.directions.google-url", () -> "http://127.0.0.1:1/");
        registry.add("app.sms.template.booking-cancelled-by-salon", () -> "a-template");
    }

    /** Making a token asks Redis; the app has its own already. */
    private final Map<UUID, String> tokens = new HashMap<>();

    @Override
    String token(UUID who) {
        return tokens.computeIfAbsent(who, super::token);
    }

    @Autowired RateLimiter limits;
    @Autowired NotificationSendJob sender;

    private static void stopRedis() {
        REDIS.getDockerClient().stopContainerCmd(REDIS.getContainerId()).withTimeout(0).exec();
    }

    private void startRedis() {
        REDIS.getDockerClient().startContainerCmd(REDIS.getContainerId()).exec();
        within(Duration.ofSeconds(20), this::answers);
    }

    private boolean answers() {
        try {
            limits.current("anything");
            return true;
        } catch (org.springframework.dao.DataAccessException notYet) {
            return false;
        }
    }

    private static void within(Duration most, BooleanSupplier happens) {
        long until = System.nanoTime() + most.toNanos();
        while (!happens.getAsBoolean()) {
            assertThat(System.nanoTime()).as("in time").isLessThan(until);
            sleep(50);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @AfterEach
    void there() {
        afterTexting = () -> {
        };
        TEXTED.clear();
        if (!Boolean.TRUE.equals(REDIS.getDockerClient().inspectContainerCmd(REDIS.getContainerId()).exec().getState().getRunning())) {
            startRedis();
        }
    }

    @AfterAll
    static void away() {
        REDIS.stop();
    }

    private Reply code(String phone) {
        return http.post().uri("/auth/otp/send").contentType(MediaType.APPLICATION_JSON).body(map("phone", phone)).exchange((rq, res) -> read(res));
    }

    private Reply way() {
        return post("/directions", map("fromLat", 17.45, "fromLng", 78.36, "salonId", salon), asha);
    }

    private Reply book(String at) {
        return http.post().uri("/bookings").headers(h -> {
            h.setBearerAuth(token(asha));
            h.set("Idempotency-Key", UUID.randomUUID().toString());
        }).contentType(MediaType.APPLICATION_JSON).body(map("salonId", salon, "serviceIds", List.of(haircut), "startAt", at))
                .exchange((rq, res) -> read(res));
    }

    private static void busy(Reply r) {
        assertThat(r.status()).as(r.text()).isEqualTo(503);
        assertThat(r.code()).isEqualTo("SERVICE_BUSY");
    }

    @Test
    void withoutRedisNobodyWaitsAndOnlyWhatNeedsItSaysSo() {
        ok(put("/me/directions", map("allowed", true), asha));
        CapturingSenders.LAST_SMS.clear();
        stopRedis();
        ok(get("/salons/" + salon, asha));   // the half second of a possible reconnect is for the first one only

        long began = System.nanoTime();
        for (int i = 0; i < 3; i++) {
            ok(get("/salons/list?lat=17.46&lng=78.36", asha));
            ok(get("/salons/" + salon, asha));
            ok(get("/me/bookings", asha));
            busy(way());
            busy(code("984801234" + i));
        }
        ok(book("2026-12-30T11:30:00Z"));
        long millis = Duration.ofNanos(System.nanoTime() - began).toMillis();
        // Before: 500 ms for each command, and most of these 16 send several
        assertThat(millis).as("16 answers").isLessThan(4_000);
        assertThat(CapturingSenders.LAST_SMS).as("no code without a count").isEmpty();

        startRedis();
        assertThat(code("9848012349").status()).isEqualTo(202);
        assertThat(CapturingSenders.LAST_SMS).containsKey("9848012349");
        assertThat(way().code()).as("Google is asked again: the fake one isn't there").isEqualTo("DIRECTIONS_UNAVAILABLE");
        for (int i = 0; i < 3; i++) {
            assertThat(limits.tryHit("after", 2, Duration.ofMinutes(1))).as("limits count again").isEqualTo(i < 2);
        }
    }

    @Test
    void aBrokenConnectionThatIsBackInAMomentIsNoErrorForAnybody() throws Exception {
        long counted = 0;
        for (int i = 0; i < 10; i++) {
            Thread cut = new Thread(() -> {
                try {
                    REDIS.execInContainer("redis-cli", "CLIENT", "KILL", "TYPE", "normal");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            cut.start();
            int asked = 0;
            while (cut.isAlive() || asked < 20) {
                counted = limits.hit("cut", Duration.ofMinutes(5));   // throws when it is refused
                asked++;
            }
            cut.join();
            assertThat(code("98480555" + (10 + i)).status()).isEqualTo(202);
        }
        assertThat(counted).isGreaterThanOrEqualTo(200);
    }

    private UUID sms(UUID who) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(NOW);
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, sms_variables, send_at, status, attempts, "
                + "next_try_at, created_at) VALUES (?, ?, 'SMS', 'BOOKING_CANCELLED_BY_SALON', 'T', 'B', 'SALON=Test', ?, 'PENDING', 0, ?, ?)", id,
                who, now, now, now);
        return id;
    }

    private String state(UUID job) {
        return jdbc.queryForObject("SELECT status || ':' || attempts FROM notification_jobs WHERE id = ?", String.class, job);
    }

    @Test
    void anSmsSentWhenRedisGoesIsNotSentAgainAndWithoutRedisSmsWaitWhilePushGoesOn() {
        UUID first = sms(asha);
        afterTexting = RedisOutageIntegrationTest::stopRedis;
        sender.runOnce();
        assertThat(TEXTED).hasSize(1);
        assertThat(state(first)).as("sent, though nobody could count it").isEqualTo("SENT:1");

        UUID second = sms(asha);
        UUID push = UUID.randomUUID();
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, send_at, status, attempts, next_try_at, created_at) "
                + "SELECT ?, user_id, 'PUSH', 'BOOKING_CONFIRMED', 'T', 'B', send_at, 'PENDING', 0, next_try_at, created_at FROM notification_jobs "
                + "WHERE id = ?", push, second);
        afterTexting = () -> {
        };
        for (int i = 0; i < 10; i++) {   // longer than its eight tries
            CLOCK.advance(Duration.ofMinutes(6));
            sender.runOnce();
        }
        assertThat(TEXTED).hasSize(1);
        assertThat(state(second)).as("waits, and no try is counted").isEqualTo("PENDING:0");
        assertThat(state(push)).as("not held up by it: she has no device").isEqualTo("NO_DEVICE:1");

        startRedis();
        CLOCK.advance(Duration.ofMinutes(1));
        sender.runOnce();
        assertThat(TEXTED).hasSize(2);
        assertThat(state(second)).isEqualTo("SENT:1");
    }
}

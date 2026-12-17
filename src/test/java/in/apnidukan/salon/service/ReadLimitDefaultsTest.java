package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.repo.CustomerStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Parameter;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The read limits Siddharth (database architect) set on 17 Dec 2026, with one replica and a 2-vCPU read copy: at most
 * 2 Customers lists and 1 heavy Dashboard read at the same moment per server (so (2 + 1) x 1 heavy reads stay below
 * 1.5 x 2). The defaults are the same in application.properties and in the code, and the third list is refused.
 */
class ReadLimitDefaultsTest {

    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");

    @Test
    void theDefaultsAreTwoListsAndOneHeavyReadInThePropertiesAndInTheCode() throws Exception {
        Properties p = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/application.properties")) {
            assertThat(in).isNotNull();
            p.load(in);
        }
        assertThat(p.getProperty("app.salon.customer-lists-at-once")).isEqualTo("${SALON_CUSTOMER_LISTS_AT_ONCE:2}");
        assertThat(p.getProperty("app.dashboard.heavy-reads-at-once")).isEqualTo("${DASHBOARD_HEAVY_READS_AT_ONCE:1}");
        // Without the properties file (a test context), the code's own default is the same
        assertThat(valueOf(SalonCustomers.class, "app.salon.customer-lists-at-once"))
                .isEqualTo("${app.salon.customer-lists-at-once:2}");
        assertThat(valueOf(SalonDashboard.class, "app.dashboard.heavy-reads-at-once"))
                .isEqualTo("${app.dashboard.heavy-reads-at-once:1}");
    }

    @Test
    void twoListsRunAtOnceAndTheThirdIsRefusedWith503() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID shop = UUID.randomUUID();
        SalonAccess access = mock(SalonAccess.class);
        when(access.ownerOrHelper(owner)).thenReturn(new SalonAccess.Caller(owner, shop, "OWNER", null, true));
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(true);
        CustomerStore store = mock(CustomerStore.class);
        CountDownLatch running = new CountDownLatch(2);
        CountDownLatch finish = new CountDownLatch(1);
        CustomerStore.Page empty = new CustomerStore.Page(new CustomerStore.Counts(0, 0, 0, 0, 0, null), List.of());
        when(store.page(any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean())).thenAnswer(i -> {
            running.countDown();
            finish.await(10, TimeUnit.SECONDS);
            return empty;
        });
        SalonCustomers customers = new SalonCustomers(access, store, mock(SalonFeatures.class), limits,
                Clock.fixed(NOW, ZoneOffset.UTC), 60, 2);
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> slow = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                slow.add(two.submit(() -> customers.page(owner, null, null, null, null)));
            }
            assertThat(running.await(10, TimeUnit.SECONDS)).as("two lists run together").isTrue();
            assertThatThrownBy(() -> customers.page(owner, null, null, null, null))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus().value()).isEqualTo(503);
                        assertThat(e.getCode()).isEqualTo("SERVICE_BUSY");
                    });
            finish.countDown();
            for (Future<?> f : slow) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            finish.countDown();
            two.shutdownNow();
        }
    }

    private static String valueOf(Class<?> type, String property) {
        for (Constructor<?> c : type.getConstructors()) {
            for (Parameter param : c.getParameters()) {
                Value v = param.getAnnotation(Value.class);
                if (v != null && v.value().startsWith("${" + property + ":")) {
                    return v.value();
                }
            }
        }
        throw new AssertionError("no @Value for " + property + " on " + type.getSimpleName());
    }
}

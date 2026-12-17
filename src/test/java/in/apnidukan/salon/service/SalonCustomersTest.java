package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.SalonCustomerResponses.CustomersPage;
import in.apnidukan.salon.domain.CustomerFilter;
import in.apnidukan.salon.repo.CustomerStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which phone number Customers shows (online customers' and walk-ins'), and the walk-in phone rule. */
class SalonCustomersTest {

    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");
    static final UUID OWNER = UUID.randomUUID();
    static final UUID SHOP = UUID.randomUUID();

    private CustomersPage page() {
        return page("OWNER");
    }

    private CustomersPage page(String role) {
        SalonAccess access = mock(SalonAccess.class);
        when(access.ownerOrHelper(OWNER)).thenReturn(new SalonAccess.Caller(OWNER, SHOP, role, null, true));
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(true);
        CustomerStore store = mock(CustomerStore.class);
        CustomerStore.Customer online = new CustomerStore.Customer(UUID.randomUUID(), UUID.randomUUID(), "Srinivas",
                "9200000001", null, 3, NOW, NOW, List.of("Haircut"), true, false, false);
        CustomerStore.Customer walkIn = new CustomerStore.Customer(UUID.randomUUID(), null, "Venu", null,
                "9848012345", 1, NOW, NOW, List.of(), false, true, false);
        when(store.page(eq(SHOP), eq(NOW), any(), eq(CustomerFilter.ALL), any(), any(), anyInt(), anyBoolean()))
                .thenReturn(new CustomerStore.Page(new CustomerStore.Counts(2, 1, 1, 0, 0, null), List.of(online, walkIn)));
        CustomersPage page = new SalonCustomers(access, store, mock(SalonFeatures.class), limits,
                Clock.fixed(NOW, ZoneOffset.UTC), 60, 3)
                .page(OWNER, null, null, null, null);
        verify(store).page(eq(SHOP), eq(NOW), any(), eq(CustomerFilter.ALL), any(), any(), anyInt(), anyBoolean());
        return page;
    }

    @Test
    void theOwnerSeesAnOnlineCustomersNumberAndAWalkIns() {
        CustomersPage page = page();
        assertThat(page.items().get(0).phone()).isEqualTo("9200000001");
        assertThat(page.items().get(0).kind()).isEqualTo("ONLINE");
        assertThat(page.items().get(1).phone()).as("typed at the counter").isEqualTo("9848012345");
        assertThat(page.items().get(1).kind()).isEqualTo("WALK_IN");
    }

    @Test
    void aHelperSeesAWalkInsTypedNumberButNoOnlineCustomersNumber() {
        CustomersPage page = page("HELPER");
        assertThat(page.items().get(0).kind()).isEqualTo("ONLINE");
        assertThat(page.items().get(0).phone()).as("the owner's only").isNull();
        assertThat(page.items().get(1).phone()).as("typed at the counter").isEqualTo("9848012345");
    }

    @Test
    void aWalkInsNumberIsStoredInTheSameFormAsAnAccountsNumber() {
        assertThat(SalonDayService.walkInPhone("+91 98480 12345")).isEqualTo("9848012345");
        assertThat(SalonDayService.walkInPhone("098480-12345")).isEqualTo("9848012345");
        assertThat(SalonDayService.walkInPhone("919848012345")).isEqualTo("9848012345");
        assertThat(SalonDayService.walkInPhone("9848012345")).isEqualTo("9848012345");
        for (String wrong : new String[] {"12345", "5848012345", "0402345678", "98480123456", "abc"}) {
            assertThatThrownBy(() -> SalonDayService.walkInPhone(wrong)).isInstanceOf(ApiException.class)
                    .hasMessageNotContaining(wrong);
        }
    }

    @Test
    void aBurstOfListsOnOneServerIsHeldAtTheBulkheadWith503AndRetryAfter() throws Exception {
        SalonAccess access = mock(SalonAccess.class);
        when(access.ownerOrHelper(OWNER)).thenReturn(new SalonAccess.Caller(OWNER, SHOP, "OWNER", null, true));
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(true);
        CustomerStore store = mock(CustomerStore.class);
        java.util.concurrent.CountDownLatch running = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch finish = new java.util.concurrent.CountDownLatch(1);
        CustomerStore.Page empty = new CustomerStore.Page(new CustomerStore.Counts(0, 0, 0, 0, 0, null), List.of());
        when(store.page(any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean())).thenAnswer(i -> {
            running.countDown();
            finish.await(10, java.util.concurrent.TimeUnit.SECONDS);
            return empty;
        }).thenReturn(empty);
        SalonCustomers customers = new SalonCustomers(access, store, mock(SalonFeatures.class), limits,
                Clock.fixed(NOW, ZoneOffset.UTC), 60, 1);
        java.util.concurrent.ExecutorService one = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<CustomersPage> slow = one.submit(() -> customers.page(OWNER, null, null, null,
                    null));
            assertThat(running.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> customers.page(OWNER, null, null, null, null))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus().value()).isEqualTo(503);
                        assertThat(e.getCode()).isEqualTo("SERVICE_BUSY");
                        assertThat(e.getRetryAfterSeconds()).isEqualTo(2L);
                    });
            finish.countDown();
            assertThat(slow.get(10, java.util.concurrent.TimeUnit.SECONDS).items()).isEmpty();
            // Its place is free again
            assertThat(customers.page(OWNER, null, null, null, null).items()).isEmpty();
        } finally {
            finish.countDown();
            one.shutdownNow();
        }
    }

    @Test
    void theDueChipUsesTheOwnGapOnGrowAndProOnly() {
        SalonAccess access = mock(SalonAccess.class);
        when(access.ownerOrHelper(OWNER)).thenReturn(new SalonAccess.Caller(OWNER, SHOP, "OWNER", null, true));
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(true);
        CustomerStore store = mock(CustomerStore.class);
        when(store.page(any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean())).thenReturn(
                new CustomerStore.Page(new CustomerStore.Counts(0, 0, 0, 0, 0, 0), List.of()));
        SalonFeatures features = mock(SalonFeatures.class);
        SalonCustomers customers = new SalonCustomers(access, store, features, limits,
                Clock.fixed(NOW, ZoneOffset.UTC), 60, 2);
        when(features.grow(SHOP)).thenReturn(true);
        customers.page(OWNER, null, CustomerFilter.DUE, null, null);
        verify(store).page(eq(SHOP), eq(NOW), any(), eq(CustomerFilter.DUE), any(), any(), anyInt(), eq(true));
        customers.page(OWNER, null, CustomerFilter.REGULAR, null, null);
        verify(store).page(eq(SHOP), eq(NOW), any(), eq(CustomerFilter.REGULAR), any(), any(), anyInt(), eq(false));
        when(features.grow(SHOP)).thenReturn(false);   // Start (or the salon dropped to it)
        customers.page(OWNER, "venu", CustomerFilter.DUE, null, null);
        verify(store).page(eq(SHOP), eq(NOW), eq("venu"), eq(CustomerFilter.DUE), any(), any(), anyInt(), eq(false));
    }
}

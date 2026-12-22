package in.apnidukan.helpdesk.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The support chat's calls a minute, without a database: refused past the limit, let through while Redis is down. */
class SupportChatCallsTest {

    private final RateLimiter limits = mock(RateLimiter.class);
    private final SupportChat chat = new SupportChat(null, null, null, null, null, null, limits, null);

    @Test
    void pastTheLimitIsRefusedAndWhileRedisIsDownEveryoneIsLetThrough() {
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(true, false)
                .thenThrow(new RedisConnectionFailureException("down"));
        UUID who = UUID.randomUUID();
        assertThatCode(() -> chat.requireCalm(who)).doesNotThrowAnyException();
        assertThatThrownBy(() -> chat.requireCalm(who)).isInstanceOf(ApiException.class)
                .hasMessageContaining("Too many tries");
        assertThatCode(() -> chat.requireCalm(who)).doesNotThrowAnyException();
    }
}

package in.apnidukan.common.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.resource.Delay;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * What a Redis that is gone costs: nothing but itself. A command is refused at once while there is no connection, instead of waiting its
 * whole 500 ms (and a request sends several: 2 to 3 seconds an answer, Siddharth's load test of 27 Dec 2026). What each caller then does is
 * its own: most limits let people through, codes and directions answer 503.
 */
@Configuration(proxyBeanMethods = false)
class RedisSettings {

    /** The client doubles its wait between tries to connect again, up to 30 seconds by itself: that long after Redis is back. */
    private static final Duration CONNECT_AGAIN_AT_MOST_EVERY = Duration.ofSeconds(2);

    @Bean
    LettuceClientOptionsBuilderCustomizer refuseAtOnceWhileDisconnected() {
        return b -> b.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
    }

    @Bean
    ClientResourcesBuilderCustomizer connectAgainSoon() {
        return b -> b.reconnectDelay(Delay.exponential(Duration.ZERO, CONNECT_AGAIN_AT_MOST_EVERY, 2, TimeUnit.MILLISECONDS));
    }

    /** In place of Spring's own: the first moment of an outage is waited out ({@link RedisGap}), so a reconnect is no error for anybody. */
    @Bean
    StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connections) {
        return new BridgedRedis(connections, new RedisGap());
    }
}

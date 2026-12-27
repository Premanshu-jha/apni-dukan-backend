package in.apnidukan.common.config;

import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Every command, script and pipeline of the template comes through this one method. */
class BridgedRedis extends StringRedisTemplate {

    private final RedisGap gap;

    BridgedRedis(RedisConnectionFactory connections, RedisGap gap) {
        super(connections);
        this.gap = gap;
    }

    @Override
    public <T> T execute(RedisCallback<T> action, boolean exposeConnection, boolean pipeline) {
        return gap.over(() -> super.execute(action, exposeConnection, pipeline));
    }
}

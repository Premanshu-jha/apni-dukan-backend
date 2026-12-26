set -euo pipefail
nproc; free -m | sed -n 2p; grep -m1 'model name' /proc/cpuinfo
mvn -B -q -Dmaven.test.skip=true package dependency:build-classpath -Dmdep.outputFile=/tmp/cp.txt -Dmdep.includeScope=runtime
cp target/*SNAPSHOT.jar /tmp/server.jar; cp -r target/classes /tmp/new-classes
# What is live today, for its migrations only
git worktree add -q /tmp/live b46b998e
(cd /tmp/live && mvn -B -q -Dmaven.test.skip=true compile dependency:build-classpath -Dmdep.outputFile=/tmp/cp-live.txt -Dmdep.includeScope=runtime)
# Run G only: owners are told between 9:00 and 21:00 in India; so that it can be tried at any hour, a second jar tells them always. Nothing else differs
sed -i 's/LocalTime FROM = LocalTime.of(9, 0)/LocalTime FROM = LocalTime.MIN/; s/LocalTime UNTIL = LocalTime.of(21, 0)/LocalTime UNTIL = LocalTime.MAX/' src/main/java/in/apnidukan/salon/service/NumberNotices.java
git diff --stat
mvn -B -q -Dmaven.test.skip=true package
cp target/*SNAPSHOT.jar /tmp/server-g.jar
git checkout -q src

# A try of the smallest fix for "Redis is down and every answer takes seconds": a third jar, for one run only
mkdir -p /tmp/jar && (cd /tmp/jar && unzip -q -o /tmp/server.jar)
J=$(for j in /tmp/jar/BOOT-INF/lib/*.jar; do unzip -l "$j" 2>/dev/null | grep -q 'LettuceClientOptionsBuilderCustomizer.class' && echo "$j"; done | head -1)
P=$(unzip -l "$J" | grep -o '[a-z/]*LettuceClientOptionsBuilderCustomizer.class' | sed 's/.class//; s#/#.#g'); echo "customizer: $P"
cat > src/main/java/in/apnidukan/config/RedisDownFast.java <<J2
package in.apnidukan.config;

import io.lettuce.core.ClientOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class RedisDownFast {
    @Bean
    $P redisDownFast() {
        return b -> b.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
    }
}
J2
mvn -B -q -Dmaven.test.skip=true package && cp target/*SNAPSHOT.jar /tmp/server-fix.jar
rm src/main/java/in/apnidukan/config/RedisDownFast.java
javac -d /tmp/load load/Load.java

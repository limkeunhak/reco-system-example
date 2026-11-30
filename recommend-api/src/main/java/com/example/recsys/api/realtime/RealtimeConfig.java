package com.example.recsys.api.realtime;

import com.example.recsys.api.config.RecsysProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import redis.embedded.RedisServer;

/**
 * recsys.redis.enabled 로 구현을 고른다.
 *  - true : RedisRealtimeStore (embedded=true 면 내장 Redis 도 이 앱이 띄운다)
 *  - false: InMemoryRealtimeStore (서버 1대 전제)
 */
@Configuration
public class RealtimeConfig {

    private static final Logger log = LoggerFactory.getLogger(RealtimeConfig.class);

    @Bean
    public RealtimeStore realtimeStore(RecsysProperties props, ObjectProvider<StringRedisTemplate> redis,
                                       CircuitBreakerRegistry cbRegistry, MeterRegistry meters,
                                       ObjectProvider<EmbeddedRedis> embedded) {
        var cfg = props.redis();
        if (cfg == null || !cfg.enabled()) {
            log.info("실시간 저장소: 프로세스 메모리 (recsys.redis.enabled=false, 서버 1대에서만 정확)");
            return new InMemoryRealtimeStore(cfg);
        }
        embedded.ifAvailable(e -> {}); // 내장 Redis 를 먼저 띄우도록 의존 순서만 건다
        log.info("실시간 저장소: Redis");
        return new RedisRealtimeStore(redis.getObject(), cbRegistry.circuitBreaker("redis"), meters, cfg);
    }

    @Bean(destroyMethod = "stop")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("${recsys.redis.enabled:false} and ${recsys.redis.embedded:false}")
    public EmbeddedRedis embeddedRedis(org.springframework.boot.autoconfigure.data.redis.RedisProperties redisProps) {
        return EmbeddedRedis.start(redisProps.getPort());
    }

    /**
     * 내장 Redis (로컬 학습용). jar 안의 redis-server 바이너리를 임시 디렉터리에 풀어 별도 프로세스로 실행한다.
     * 포트가 이미 쓰이고 있으면(다른 Redis 가 떠 있으면) 그걸 그대로 쓴다.
     */
    public static final class EmbeddedRedis {
        private final RedisServer server;

        private EmbeddedRedis(RedisServer server) {
            this.server = server;
        }

        static EmbeddedRedis start(int port) {
            try {
                RedisServer s = new RedisServer(port);
                s.start();
                log.info("내장 Redis 시작: localhost:{}", port);
                return new EmbeddedRedis(s);
            } catch (Exception e) {
                log.warn("내장 Redis 를 띄우지 못했습니다 (이미 떠 있는 Redis 를 쓰거나, Redis 없이 fail-open 으로 동작): {}", e.toString());
                return new EmbeddedRedis(null);
            }
        }

        public void stop() {
            try {
                if (server != null) server.stop();
            } catch (Exception ignored) {
                // 종료 중 오류는 무시
            }
        }
    }
}

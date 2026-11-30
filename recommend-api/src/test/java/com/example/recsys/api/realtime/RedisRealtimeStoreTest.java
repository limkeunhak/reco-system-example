package com.example.recsys.api.realtime;

import com.example.recsys.api.config.RecsysProperties;
import com.example.recsys.api.domain.ScoredItem;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import redis.embedded.RedisServer;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 내장 Redis(실제 redis-server 프로세스)로 키 설계와 TTL 을 검증한다. */
class RedisRealtimeStoreTest {

    static RedisServer server;
    static LettuceConnectionFactory factory;
    static StringRedisTemplate template;
    static RedisRealtimeStore store;

    private static final RecsysProperties.Redis CFG = new RecsysProperties.Redis(true, false, 3, Duration.ofHours(1), Duration.ofMinutes(5));

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) { port = s.getLocalPort(); }
        server = new RedisServer(port);
        server.start();
        factory = connect(port);
        template = new StringRedisTemplate(factory);
        store = new RedisRealtimeStore(template, CircuitBreaker.ofDefaults("redis-test"), new SimpleMeterRegistry(), CFG);
    }

    static LettuceConnectionFactory connect(int port) {
        var f = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", port),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(300)).build());
        f.afterPropertiesSet();
        f.start();
        return f;
    }

    @AfterAll
    static void stop() throws Exception {
        factory.destroy();
        server.stop();
    }

    @Test
    void recentItemsAreDedupedCappedAndExpire() {
        for (long item : new long[]{1, 2, 3, 2, 4}) store.recordInteraction(100, item);
        assertThat(store.recentItems(100, 10)).containsExactly(4L, 2L, 3L); // 최신 먼저, 중복 제거, 최대 3개
        assertThat(template.getExpire("recent:100")).isPositive();          // TTL 이 걸려 있다
    }

    @Test
    void impressionsCountPerUserPerDay() {
        store.recordImpression(200, 7);
        store.recordImpression(200, 7);
        store.recordImpression(200, 8);
        assertThat(store.todayImpressions(200)).containsEntry(7L, 2).containsEntry(8L, 1);
        assertThat(store.todayImpressions(201)).isEmpty();
    }

    @Test
    void l2CacheRoundTrip() {
        var list = List.of(new ScoredItem(1, 0.5), new ScoredItem(2, 0.25));
        assertThat(store.getCachedCandidates("v1:item_cf:9")).isEmpty();
        store.putCachedCandidates("v1:item_cf:9", list);
        assertThat(store.getCachedCandidates("v1:item_cf:9")).contains(list);
        assertThat(template.getExpire("cand:v1:item_cf:9")).isBetween(1L, 300L);
    }

    /** 4단계 리뷰 #13: 배치 갱신은 파이프라인 한 번으로, 결과는 건별 호출과 같다 */
    @Test
    void recordAllPipelinesMixedUpdates() {
        store.recordAll(List.of(new RealtimeStore.Update(300, 1, true), new RealtimeStore.Update(300, 1, true),
                new RealtimeStore.Update(300, 5, false), new RealtimeStore.Update(300, 6, false)));
        assertThat(store.todayImpressions(300)).containsEntry(1L, 2);
        assertThat(store.recentItems(300, 10)).containsExactly(6L, 5L);
        assertThat(template.getExpire("recent:300")).isPositive();
    }

    @Test
    void redisDownIsFailOpen() throws Exception {
        int deadPort;
        try (ServerSocket s = new ServerSocket(0)) { deadPort = s.getLocalPort(); }
        var deadFactory = connect(deadPort);
        try {
            var dead = new RedisRealtimeStore(new StringRedisTemplate(deadFactory), CircuitBreaker.ofDefaults("dead"), new SimpleMeterRegistry(), CFG);
            dead.recordInteraction(1, 1);       // 예외가 나면 안 된다
            assertThat(dead.recentItems(1, 5)).isEmpty();
            assertThat(dead.todayImpressions(1)).isEmpty();
            assertThat(dead.getCachedCandidates("x")).isEmpty();
        } finally {
            deadFactory.destroy();
        }
    }
}

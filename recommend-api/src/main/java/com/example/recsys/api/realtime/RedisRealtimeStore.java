package com.example.recsys.api.realtime;

import com.example.recsys.api.config.RecsysProperties;
import com.example.recsys.api.domain.ScoredItem;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Redis 구현. 키 설계:
 * <pre>
 *  recent:{userId}           LIST   최근 행동 상품 (LPUSH + LTRIM 으로 길이 제한, TTL 24h)
 *  freq:{yyyyMMdd}:{userId}  HASH   상품ID → 오늘 노출 횟수 (HINCRBY, TTL 2일) — 유저 하나당 키 하나라 HGETALL 한 번에 읽는다
 *  cand:{version}:{algo}:{userId}  STRING  후보 목록 (L2 캐시, TTL 10m). 키에 모델 버전이 있어 버전이 바뀌면 자연히 미스
 * </pre>
 * 모든 키에 TTL 을 건다. TTL 없는 키는 메모리를 계속 먹다가 결국 Redis 를 죽인다.
 *
 * 모든 호출은 서킷브레이커 "redis" 로 감싸고, 실패하면 빈 값을 돌려준다 (fail-open).
 * Redis 가 느려지면 명령 타임아웃(200ms) × 호출 수만큼 추천이 느려지므로, 서킷이 열리면 아예 부르지 않는다.
 */
public class RedisRealtimeStore implements RealtimeStore {

    private static final Logger log = LoggerFactory.getLogger(RedisRealtimeStore.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private final StringRedisTemplate redis;
    private final CircuitBreaker cb;
    private final MeterRegistry meters;
    private final int recentSize;
    private final Duration recentTtl;
    private final Duration l2Ttl;

    public RedisRealtimeStore(StringRedisTemplate redis, CircuitBreaker cb, MeterRegistry meters, RecsysProperties.Redis cfg) {
        this.redis = redis;
        this.cb = cb;
        this.meters = meters;
        this.recentSize = cfg.recentSize();
        this.recentTtl = cfg.recentTtl();
        this.l2Ttl = cfg.l2Ttl();
    }

    @Override
    public void recordInteraction(long userId, long itemId) {
        run("recent_write", () -> {
            String key = "recent:" + userId;
            redis.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) conn -> {
                byte[] k = key.getBytes();
                byte[] v = String.valueOf(itemId).getBytes();
                conn.listCommands().lRem(k, 0, v);          // 같은 상품 중복 제거
                conn.listCommands().lPush(k, v);
                conn.listCommands().lTrim(k, 0, recentSize - 1);
                conn.keyCommands().expire(k, recentTtl.toSeconds());
                return null;
            });
            return null;
        }, null);
    }

    @Override
    public List<Long> recentItems(long userId, int limit) {
        return run("recent_read", () -> {
            List<String> raw = redis.opsForList().range("recent:" + userId, 0, limit - 1);
            return raw == null ? List.<Long>of() : raw.stream().map(Long::parseLong).toList();
        }, List.of());
    }

    @Override
    public void recordImpression(long userId, long itemId) {
        run("freq_write", () -> {
            String key = freqKey(userId);
            redis.opsForHash().increment(key, String.valueOf(itemId), 1);
            redis.expire(key, Duration.ofDays(2));
            return null;
        }, null);
    }

    @Override
    public Map<Long, Integer> todayImpressions(long userId) {
        return run("freq_read", () -> {
            Map<Object, Object> raw = redis.opsForHash().entries(freqKey(userId));
            Map<Long, Integer> out = new HashMap<>();
            raw.forEach((k, v) -> out.put(Long.parseLong(k.toString()), Integer.parseInt(v.toString())));
            return out;
        }, Map.of());
    }

    @Override
    public Optional<List<ScoredItem>> getCachedCandidates(String key) {
        Optional<List<ScoredItem>> hit = run("l2_read", () -> Optional.ofNullable(redis.opsForValue().get("cand:" + key))
                .map(RealtimeStore::decode), Optional.empty());
        meters.counter("recsys.l2cache", "result", hit.isPresent() ? "hit" : "miss").increment();
        return hit;
    }

    @Override
    public void putCachedCandidates(String key, List<ScoredItem> candidates) {
        run("l2_write", () -> {
            redis.opsForValue().set("cand:" + key, RealtimeStore.encode(candidates), l2Ttl);
            return null;
        }, null);
    }

    /**
     * 배치 이벤트를 파이프라인 한 번으로 (요청 하나 = Redis 왕복 1번). 예전엔 건마다 2~4번 왕복해서 200건 배치면 수백 RTT 였다.
     */
    @Override
    public void recordAll(List<Update> updates) {
        if (updates.isEmpty()) return;
        run("batch_write", () -> {
            redis.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) conn -> {
                for (Update u : updates) {
                    byte[] v = String.valueOf(u.itemId()).getBytes();
                    if (u.impression()) {
                        byte[] k = freqKey(u.userId()).getBytes();
                        conn.hashCommands().hIncrBy(k, v, 1);
                        conn.keyCommands().expire(k, Duration.ofDays(2).toSeconds());
                    } else {
                        byte[] k = ("recent:" + u.userId()).getBytes();
                        conn.listCommands().lRem(k, 0, v);
                        conn.listCommands().lPush(k, v);
                        conn.listCommands().lTrim(k, 0, recentSize - 1);
                        conn.keyCommands().expire(k, recentTtl.toSeconds());
                    }
                }
                return null;
            });
            return null;
        }, null);
    }

    @Override
    public String backend() {
        return "redis";
    }

    private static String freqKey(long userId) {
        return "freq:" + LocalDate.now().format(DAY) + ":" + userId;
    }

    private <T> T run(String op, Supplier<T> call, T fallback) {
        try {
            return cb.executeSupplier(call);
        } catch (Exception e) {
            meters.counter("recsys.redis.errors", "op", op).increment();
            log.debug("redis {} 실패 (생략하고 진행): {}", op, e.toString());
            return fallback;
        }
    }
}

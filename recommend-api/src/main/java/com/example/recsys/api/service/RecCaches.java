package com.example.recsys.api.service;

import com.example.recsys.api.config.RecsysProperties;
import com.example.recsys.api.domain.ScoredItem;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Caffeine 로컬 캐시 모음.
 *
 * <p>추천 후보는 배치로 미리 계산된 "읽기 전용" 데이터라서 캐시 효율이 매우 좋다. 같은 유저가 상점을 여러 번 열어도
 * DB 는 한 번만 친다. 키에 모델 버전을 넣어서 버전이 바뀌면 자연히 다른 키가 된다 (전환 시 invalidateAll 은 메모리 회수 목적).
 *
 * <p>로컬 캐시 vs Redis 같은 원격 캐시: 로컬은 네트워크 없이 ns~µs 단위로 빠르지만 서버마다 따로 데우고(warm-up)
 * 메모리를 각자 쓴다. 대규모에선 로컬(L1) + Redis(L2) 2단으로 많이 쓴다.
 */
@Component
public class RecCaches {

    private final Cache<String, List<ScoredItem>> candidates;
    private final Cache<String, List<ScoredItem>> similar;
    private final Cache<Long, Set<Long>> owned;
    /** 유저 속성(레벨/결제 등급). 없는 유저도 Optional.empty() 로 캐시해 DB 를 반복 조회하지 않는다 */
    private final Cache<Long, java.util.Optional<com.example.recsys.api.domain.UserProfile>> profiles;

    public RecCaches(RecsysProperties props, MeterRegistry registry) {
        var c = props.cache();
        this.candidates = Caffeine.newBuilder().maximumSize(c.candidatesMaxSize()).expireAfterWrite(c.candidatesTtl()).recordStats().build();
        this.similar = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(c.candidatesTtl()).recordStats().build();
        // 보유 상품은 상태가 바뀌는 데이터라 TTL 을 짧게 둔다
        this.owned = Caffeine.newBuilder().maximumSize(c.candidatesMaxSize()).expireAfterWrite(c.ownedTtl()).recordStats().build();
        // /actuator/prometheus 에 cache_gets_total{cache="candidates",result="hit"} 등으로 노출된다
        CaffeineCacheMetrics.monitor(registry, candidates, "candidates");
        CaffeineCacheMetrics.monitor(registry, similar, "similar");
        this.profiles = Caffeine.newBuilder().maximumSize(c.candidatesMaxSize()).expireAfterWrite(java.time.Duration.ofMinutes(10)).recordStats().build();
        CaffeineCacheMetrics.monitor(registry, owned, "owned");
        CaffeineCacheMetrics.monitor(registry, profiles, "profiles");
    }

    public Cache<String, List<ScoredItem>> candidates() {
        return candidates;
    }

    public Cache<String, List<ScoredItem>> similar() {
        return similar;
    }

    public Cache<Long, Set<Long>> owned() {
        return owned;
    }

    public Cache<Long, java.util.Optional<com.example.recsys.api.domain.UserProfile>> profiles() {
        return profiles;
    }

    public void invalidateAll() {
        profiles.invalidateAll();
        candidates.invalidateAll();
        similar.invalidateAll();
        owned.invalidateAll();
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("candidates", describe(candidates));
        m.put("similar", describe(similar));
        m.put("owned", describe(owned));
        m.put("profiles", describe(profiles));
        return m;
    }

    private static Map<String, Object> describe(Cache<?, ?> cache) {
        CacheStats s = cache.stats();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("size", cache.estimatedSize());
        m.put("hits", s.hitCount());
        m.put("misses", s.missCount());
        m.put("hitRate", Math.round(s.hitRate() * 1000) / 1000.0);
        m.put("evictions", s.evictionCount());
        return m;
    }
}

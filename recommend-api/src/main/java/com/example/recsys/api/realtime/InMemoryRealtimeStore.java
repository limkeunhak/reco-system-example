package com.example.recsys.api.realtime;

import com.example.recsys.api.config.RecsysProperties;
import com.example.recsys.api.domain.ScoredItem;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * recsys.redis.enabled=false 일 때의 대체 구현 (프로세스 메모리).
 * 서버가 1대일 때만 Redis 구현과 같은 의미다. 여러 대면 최근 행동/노출 횟수가 서버별로 갈라진다.
 * L2 캐시는 이미 L1(Caffeine)이 있으므로 의미가 없어 아무것도 하지 않는다.
 */
public class InMemoryRealtimeStore implements RealtimeStore {

    private final int recentSize;
    private final Cache<Long, Deque<Long>> recent;
    /** 키 = 날짜:유저 */
    private final Cache<String, Map<Long, Integer>> impressions =
            Caffeine.newBuilder().expireAfterWrite(Duration.ofDays(2)).maximumSize(200_000).build();

    public InMemoryRealtimeStore(RecsysProperties.Redis cfg) {
        this.recentSize = cfg == null ? 20 : cfg.recentSize();
        this.recent = Caffeine.newBuilder()
                .expireAfterWrite(cfg == null || cfg.recentTtl() == null ? Duration.ofHours(24) : cfg.recentTtl())
                .maximumSize(200_000).build();
    }

    @Override
    public void recordInteraction(long userId, long itemId) {
        Deque<Long> q = recent.get(userId, k -> new ArrayDeque<>());
        synchronized (q) {
            q.remove(itemId);
            q.addFirst(itemId);
            while (q.size() > recentSize) q.removeLast();
        }
    }

    @Override
    public List<Long> recentItems(long userId, int limit) {
        Deque<Long> q = recent.getIfPresent(userId);
        if (q == null) return List.of();
        synchronized (q) {
            return q.stream().limit(limit).toList();
        }
    }

    @Override
    public void recordImpression(long userId, long itemId) {
        impressions.get(LocalDate.now() + ":" + userId, k -> new ConcurrentHashMap<>()).merge(itemId, 1, Integer::sum);
    }

    @Override
    public Map<Long, Integer> todayImpressions(long userId) {
        Map<Long, Integer> m = impressions.getIfPresent(LocalDate.now() + ":" + userId);
        return m == null ? Map.of() : Map.copyOf(m);
    }

    @Override
    public Optional<List<ScoredItem>> getCachedCandidates(String key) {
        return Optional.empty();
    }

    @Override
    public void putCachedCandidates(String key, List<ScoredItem> candidates) {}

    @Override
    public String backend() {
        return "memory";
    }
}

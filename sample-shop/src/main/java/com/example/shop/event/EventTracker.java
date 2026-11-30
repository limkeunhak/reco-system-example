package com.example.shop.event;

import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 노출(impression)·클릭(click)·구매(purchase) 이벤트의 입구.
 *
 * 1) 귀속 정보 채우기: requestId 로 "그때 보여준 응답"(ServedContext)을 찾아 실험군·모델 버전·위치·source 를 서버가 채운다.
 * 2) 중복 제거: 같은 응답(requestId)의 같은 상품 노출/클릭은 1번만 센다.
 *    (스크롤을 올렸다 내리거나, IntersectionObserver 가 여러 번 불리거나, 재전송돼도 CTR 이 부풀지 않게)
 * 3) 로컬 기록(EventStore) + recommend-api 비동기 전달(EventForwarder).
 */
@Service
public class EventTracker {

    private static final int SERVED_CAPACITY = 20_000;
    private static final int DEDUP_CAPACITY = 200_000;

    private final EventStore store;
    private final EventForwarder forwarder;

    private final Map<String, ServedContext> served = lru(SERVED_CAPACITY);
    private final Map<String, Boolean> seen = lru(DEDUP_CAPACITY);

    public EventTracker(EventStore store, EventForwarder forwarder) {
        this.store = store;
        this.forwarder = forwarder;
    }

    private static <K, V> Map<K, V> lru(int capacity) {
        return new LinkedHashMap<>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > capacity;
            }
        };
    }

    public synchronized void rememberServed(ServedContext ctx) {
        served.put(ctx.requestId(), ctx);
    }

    public synchronized ServedContext served(String requestId) {
        return requestId == null ? null : served.get(requestId);
    }

    /** 클라이언트/시뮬레이터가 보낸 원시 입력 */
    public record Input(String eventType, long itemId, String requestId, String slot, Integer position) {}

    /** @return 기록된 이벤트, 중복이면 null */
    public ShopEvent track(long userId, Input in, boolean simulated) {
        String type = in.eventType() == null ? "" : in.eventType().toLowerCase();
        if (!type.equals("impression") && !type.equals("click") && !type.equals("purchase")) {
            throw new IllegalArgumentException("eventType 은 impression, click, purchase 중 하나: " + in.eventType());
        }
        ShopEvent e;
        synchronized (this) {
            ServedContext ctx = in.requestId() == null ? null : served.get(in.requestId());
            if (ctx != null && ctx.userId() != userId) ctx = null; // 남의 응답 requestId 로는 귀속하지 않는다
            ServedContext.Card card = ctx == null ? null : ctx.cards().get(in.itemId());

            if (!type.equals("purchase")) {
                String key = type + "|" + (in.requestId() != null ? in.requestId() : "u" + userId + "|" + in.slot()) + "|" + in.itemId();
                if (seen.put(key, Boolean.TRUE) != null) return null;
            }
            e = new ShopEvent(
                    "s" + UUID.randomUUID().toString().replace("-", ""),
                    LocalDateTime.now(), userId, in.itemId(), type,
                    ctx != null ? ctx.slot() : in.slot(),
                    in.requestId(),
                    card != null ? Integer.valueOf(card.position()) : in.position(),
                    ctx != null ? ctx.modelVersion() : null,
                    ctx != null ? ctx.experimentGroup() : null,
                    card != null ? card.source() : null,
                    ctx != null && ctx.bffFallback(),
                    simulated);
        }
        store.append(e);
        forwarder.enqueue(e);
        return e;
    }

    public synchronized void clearDedup() {
        seen.clear();
        served.clear();
    }
}

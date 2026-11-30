package com.example.recsys.api.service;

import com.example.recsys.api.domain.Item;
import com.example.recsys.api.ops.RecMetrics;
import com.example.recsys.api.repository.ServingRepository;
import com.example.recsys.api.web.ApiException;
import com.example.recsys.api.web.dto.EventRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 노출/클릭/구매 이벤트 수집.
 * ① 검증 → ② 파일(raw 로그)에 기록 → ②' 실시간 저장소(Redis) 갱신 → ③ 1회성 상품 구매면 보유 테이블에 즉시 반영 + 캐시 무효화
 * ③ 덕분에 "방금 산 코스튬을 또 추천" 하는 일이 다음 배치까지 기다리지 않고 바로 사라진다 (준실시간 피드백).
 */
@Service
public class EventService {

    private static final Logger log = LoggerFactory.getLogger(EventService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    static final java.time.Duration MAX_CLOCK_SKEW = java.time.Duration.ofMinutes(5);

    private final CatalogService catalog;
    private final EventSink sink;
    private final ServingRepository repository;
    private final RecCaches caches;
    private final RecMetrics metrics;
    private final com.example.recsys.api.realtime.RealtimeStore realtime;

    public EventService(CatalogService catalog, EventSink sink, ServingRepository repository, RecCaches caches, RecMetrics metrics,
                        com.example.recsys.api.realtime.RealtimeStore realtime) {
        this.catalog = catalog;
        this.sink = sink;
        this.repository = repository;
        this.caches = caches;
        this.metrics = metrics;
        this.realtime = realtime;
    }

    /** 검증을 통과해 기록할 준비가 된 이벤트 한 건 */
    public record Prepared(String eventId, Map<String, Object> row, String type, long userId, long itemId, boolean oneTime, LocalDateTime ts) {}

    public String collect(EventRequest req, String requestIdFallback) {
        Prepared p = prepare(req, requestIdFallback);
        commit(java.util.List.of(p));
        return p.eventId();
    }

    /** 검증 + 기록할 행 만들기. 잘못된 이벤트면 ApiException (아무것도 기록하지 않음) */
    public Prepared prepare(EventRequest req, String requestIdFallback) {
        Item item = catalog.find(req.itemId())
                .orElseThrow(() -> ApiException.badRequest("UNKNOWN_ITEM", "존재하지 않는 상품입니다: " + req.itemId()));
        String type = req.eventType().toLowerCase();
        LocalDateTime now = LocalDateTime.now();
        // 미래 시각 거부 (1단계 리뷰 #3): 시계가 틀린 클라이언트의 이벤트 한 건이 배치의 시간 분할(train/test)을 밀어낼 수 있다.
        // 기기 시계 오차를 감안해 5분까지는 허용한다. 과거 시각은 늦게 도착한 정상 이벤트(오프라인 재전송 등)일 수 있어 받는다.
        if (req.ts() != null && req.ts().isAfter(now.plus(MAX_CLOCK_SKEW))) {
            metrics.recordEvent("rejected_future_ts");
            throw ApiException.badRequest("INVALID_TS", "이벤트 시각이 서버 시각보다 미래입니다: " + req.ts() + " (서버 " + now.withNano(0) + ")");
        }
        LocalDateTime ts = req.ts() != null ? req.ts() : now;
        String eventId = "a" + UUID.randomUUID().toString().replace("-", "");

        // 필드 이름은 pipeline ingest_api_events.sql 의 컬럼과 맞춘다 (snake_case)
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event_id", eventId);
        ev.put("ts", TS.format(ts));
        ev.put("user_id", req.userId());
        ev.put("item_id", req.itemId());
        ev.put("event_type", type);
        ev.put("slot", req.slot() == null ? "unknown" : req.slot());
        ev.put("request_id", req.requestId() == null ? requestIdFallback : req.requestId());
        ev.put("model_version", req.modelVersion());
        ev.put("experiment_group", req.experimentGroup());
        ev.put("position", req.position());
        ev.put("source", req.source());
        return new Prepared(eventId, ev, type, req.userId(), req.itemId(), item.oneTime(), ts);
    }

    /**
     * 준비된 이벤트들을 한 번에 기록한다: 파일 append 1번, Redis 파이프라인 1번 (4단계 리뷰 #13).
     * 단건 API 도 같은 경로(목록 1개)를 탄다.
     */
    public void commit(java.util.List<Prepared> events) {
        if (events.isEmpty()) return;
        sink.writeAll(events.stream().map(Prepared::row).toList());
        events.forEach(e -> metrics.recordEvent(e.type()));

        // 실시간 피처 갱신 (Redis): 노출 → 빈도 제한 카운트, 클릭/구매 → 최근 행동 (model-server 재랭킹 입력)
        realtime.recordAll(events.stream()
                .map(e -> new com.example.recsys.api.realtime.RealtimeStore.Update(e.userId(), e.itemId(), e.type().equals("impression")))
                .toList());

        for (Prepared e : events) {
            if (!e.type().equals("purchase") || !e.oneTime()) continue;
            try {
                repository.insertOwned(e.userId(), e.itemId(), e.ts());
                caches.owned().invalidate(e.userId());
            } catch (Exception ex) {
                // 이벤트 자체는 파일에 남았으므로 다음 배치에서 보정된다
                log.warn("보유 상품 실시간 반영 실패 userId={} itemId={} : {}", e.userId(), e.itemId(), ex.toString());
            }
        }
    }
}

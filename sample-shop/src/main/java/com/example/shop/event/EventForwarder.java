package com.example.shop.event;

import com.example.shop.config.ShopProperties;
import com.example.shop.recapi.RecCall;
import com.example.shop.recapi.RecommendApiClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 이벤트를 recommend-api POST /v1/events 로 비동기 전달한다.
 *
 * <ul>
 *   <li>요청 스레드는 큐에 넣고 바로 돌아간다 → recommend-api 가 느리거나 죽어도 상점 화면·구매가 막히지 않는다.</li>
 *   <li>스케줄러가 flush-interval 마다 batch-size 건씩 묶어 POST /v1/events/batch 로 보낸다 (3단계).
 *       예전엔 단건 API 로 한 건씩 보내 초당 50건이 한계였고, 시뮬레이터가 초당 1,700건을 만들자 큐가 넘쳐 1,983건이 버려졌다.
 *       배치로 보내면 HTTP 왕복 한 번에 200건. 실무에선 Kafka 같은 수집기를 둔다.</li>
 *   <li>배치 중 일부만 거절되면(모르는 상품 등) 그 건만 버린다. 배치 API 가 없는 서버(404)면 단건 전송으로 자동 전환.</li>
 *   <li>실패하면 다시 큐에 넣고 이번 flush 를 멈춘다 (죽은 서버를 계속 두드리지 않음). 3번 실패하면 버린다.</li>
 *   <li>큐가 가득 차면 새 이벤트를 버린다 (메모리 보호). 버린 건수는 /api/ops 로 보인다 → 유실을 "모르는 채로" 두지 않는다.</li>
 * </ul>
 */
@Component
public class EventForwarder {

    private static final Logger log = LoggerFactory.getLogger(EventForwarder.class);
    static final int MAX_ATTEMPTS = 3;

    private record Pending(ShopEvent event, int attempts) {}

    private final RecommendApiClient client;
    private final ShopProperties.Events cfg;
    private final LinkedBlockingQueue<Pending> queue;
    private final AtomicLong enqueued = new AtomicLong();
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong failedAttempts = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private volatile String lastError;
    private volatile Instant lastSuccessAt;
    private volatile boolean batchApi;

    public EventForwarder(RecommendApiClient client, ShopProperties props) {
        this.client = client;
        this.cfg = props.events();
        this.queue = new LinkedBlockingQueue<>(Math.max(1, cfg.queueCapacity()));
        this.batchApi = cfg.useBatchApi();
    }

    /** 절대 블록하지 않는다. */
    public void enqueue(ShopEvent e) {
        if (!cfg.forwardEnabled()) return;
        if (queue.offer(new Pending(e, 0))) {
            enqueued.incrementAndGet();
        } else {
            dropped.incrementAndGet();
        }
    }

    @Scheduled(fixedDelayString = "${shop.events.flush-interval:1s}", initialDelayString = "${shop.events.flush-interval:1s}")
    public void scheduledFlush() {
        // 시뮬레이터가 한꺼번에 많이 넣으면 한 번에 여러 배치를 비운다 (단, 실패하면 즉시 중단)
        for (int i = 0; i < 20 && !queue.isEmpty(); i++) {
            if (!flushOnce()) break;
        }
    }

    /** 배치 하나를 보낸다. 성공하면 true (일부 건이 거절돼도 요청 자체가 성공하면 true). */
    public synchronized boolean flushOnce() {
        List<Pending> batch = new ArrayList<>(cfg.batchSize());
        queue.drainTo(batch, Math.max(1, cfg.batchSize()));
        if (batch.isEmpty()) return true;
        return batchApi ? sendBatch(batch) : sendOneByOne(batch);
    }

    private boolean sendBatch(List<Pending> batch) {
        List<Map<String, Object>> body = batch.stream().map(p -> toRequest(p.event(), cfg.includePosition())).toList();
        RecCall<RecommendApiClient.BatchResult> r = client.postEventBatch(body);
        if (r.outcome() == RecCall.Outcome.OK && r.body() != null) {
            int rejected = r.body().rejected() == null ? 0 : r.body().rejected().size();
            sent.addAndGet(batch.size() - rejected);
            if (rejected > 0) {
                // 건별 거절 = 다시 보내도 같은 이유로 거절된다 → 버리고 세기만 한다
                dropped.addAndGet(rejected);
                var first = r.body().rejected().get(0);
                lastError = "REJECTED " + first.code() + " (" + rejected + "건) " + first.message();
            }
            lastSuccessAt = Instant.now();
            return true;
        }
        failedAttempts.incrementAndGet();
        lastError = r.outcome() + " " + r.error();
        if (r.outcome() == RecCall.Outcome.HTTP_4XX && r.error() != null && r.error().contains("404")) {
            log.warn("recommend-api 에 배치 API 가 없어 단건 전송으로 바꿉니다: {}", r.error());
            batchApi = false;
            batch.forEach(this::requeue);          // 시도 횟수는 그대로
            return false;
        }
        for (Pending p : batch) {
            if (r.outcome() == RecCall.Outcome.HTTP_4XX || p.attempts() + 1 >= MAX_ATTEMPTS) dropped.incrementAndGet();
            else requeue(new Pending(p.event(), p.attempts() + 1));
        }
        return false;
    }

    private boolean sendOneByOne(List<Pending> batch) {
        for (int i = 0; i < batch.size(); i++) {
            Pending p = batch.get(i);
            RecCall<Void> r = client.postEvent(toRequest(p.event(), cfg.includePosition()));
            if (r.outcome() == RecCall.Outcome.OK) {
                sent.incrementAndGet();
                lastSuccessAt = Instant.now();
                continue;
            }
            failedAttempts.incrementAndGet();
            lastError = r.outcome() + " " + r.error();
            if (r.outcome() == RecCall.Outcome.HTTP_4XX || p.attempts() + 1 >= MAX_ATTEMPTS) {
                // 4xx 는 다시 보내도 똑같이 거절된다 (예: 추천 서버가 모르는 상품) → 바로 버림
                dropped.incrementAndGet();
                log.debug("이벤트 전달 포기 {} : {}", p.event().eventId(), lastError);
            } else {
                requeue(new Pending(p.event(), p.attempts() + 1));
            }
            for (int j = i + 1; j < batch.size(); j++) requeue(batch.get(j)); // 아직 시도하지 않은 것들은 시도 횟수 그대로
            return false;
        }
        return true;
    }

    private void requeue(Pending p) {
        if (!queue.offer(p)) dropped.incrementAndGet();
    }

    /** recommend-api EventRequest 필드 이름에 맞춘 요청 본문 */
    static Map<String, Object> toRequest(ShopEvent e, boolean includePosition) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("userId", e.userId());
        m.put("itemId", e.itemId());
        m.put("eventType", e.eventType());
        if (e.slot() != null) m.put("slot", e.slot());
        if (e.requestId() != null) m.put("requestId", e.requestId());
        if (e.modelVersion() != null) m.put("modelVersion", e.modelVersion());
        if (e.experimentGroup() != null) m.put("experimentGroup", e.experimentGroup());
        m.put("ts", e.ts().truncatedTo(ChronoUnit.SECONDS).toString());
        // recommend-api EventRequest 의 position/source (3단계에서 추가) → 웨어하우스 stg.events.position / rec_source 까지 간다.
        // position: 위치 편향 분석, source: 캠페인 고정(campaign_pin) 효과와 알고리즘 효과 분리. include-position=false 로 끌 수 있음.
        if (includePosition && e.position() != null) m.put("position", e.position());
        // bff_default(게임 서버 기본 진열) 도 그대로 보낸다: 추천 서버가 응답하지 못한 동안의 노출이라는 표시
        if (e.source() != null) m.put("source", e.source().length() > 32 ? e.source().substring(0, 32) : e.source());
        return m;
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("forwardEnabled", cfg.forwardEnabled());
        m.put("queued", queue.size());
        m.put("enqueued", enqueued.get());
        m.put("sent", sent.get());
        m.put("failedAttempts", failedAttempts.get());
        m.put("dropped", dropped.get());
        m.put("lastSuccessAt", lastSuccessAt);
        m.put("lastError", lastError);
        return m;
    }

    public int queued() {
        return queue.size();
    }
}

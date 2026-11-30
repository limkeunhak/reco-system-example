package com.example.recsys.api.ops;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * 추천 도메인 커스텀 메트릭 (Micrometer → /actuator/prometheus).
 *
 * <pre>
 *  recsys_recommendations_total{endpoint, slot, group, algorithm, fallback, reason}
 *  recsys_recommendation_latency_seconds_bucket{endpoint, group}       (히스토그램 → p95/p99)
 *  recsys_events_total{type}
 *  recsys_model_swaps_total
 * </pre>
 * fallback 비율(PromQL) = sum(rate(recsys_recommendations_total{fallback="true"}[5m])) / sum(rate(recsys_recommendations_total[5m]))
 * 이 값이 갑자기 뛰면 "모델 데이터가 비었거나 DB 가 아프다" 는 신호라 알람 대상이다.
 *
 * <p>주의: 태그 값은 종류가 적은 것만 (userId 같은 걸 태그로 넣으면 시계열이 폭발한다 = high cardinality).
 */
@Component
public class RecMetrics {

    private final MeterRegistry registry;
    private final Counter swaps;
    private final LongAdder total = new LongAdder();
    private final LongAdder fallbacks = new LongAdder();

    public RecMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.swaps = Counter.builder("recsys.model.swaps").description("모델 버전 전환 횟수").register(registry);
    }

    public void recordRequest(String endpoint, String slot, String group, String algorithm, boolean fallback, String reason, long nanos) {
        Counter.builder("recsys.recommendations")
                .tag("endpoint", endpoint).tag("slot", slot).tag("group", group).tag("algorithm", algorithm)
                .tag("fallback", String.valueOf(fallback)).tag("reason", reason == null ? "none" : reason)
                .register(registry).increment();
        Timer.builder("recsys.recommendation.latency")
                .tag("endpoint", endpoint).tag("group", group)
                .publishPercentileHistogram()
                .register(registry).record(nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
        total.increment();
        if (fallback) fallbacks.increment();
    }

    /**
     * 부가 조회가 실패했지만 서비스는 계속한 경우 (fail-open). recsys_fail_open_total{dependency, error}.
     * 예: owned_items 가 늘면 "이미 산 1회성 상품이 다시 노출되고 있다" 는 뜻이라 알람 대상이다.
     */
    public void failOpen(String dependency, Exception e) {
        Counter.builder("recsys.fail_open").tag("dependency", dependency)
                .tag("error", e.getClass().getSimpleName()).register(registry).increment();
    }

    public void recordEvent(String type) {
        Counter.builder("recsys.events").tag("type", type).register(registry).increment();
    }

    public void modelSwapped() {
        swaps.increment();
    }

    /** /admin/stats 용 간단 요약 (프로세스 시작 이후 누적) */
    public Map<String, Object> summary() {
        long t = total.sum(), f = fallbacks.sum();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requests", t);
        m.put("fallbacks", f);
        m.put("fallbackRatio", t == 0 ? 0 : Math.round(1000.0 * f / t) / 1000.0);
        m.put("modelSwaps", (long) swaps.count());
        return m;
    }
}

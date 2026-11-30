package com.example.recsys.api.service;

import com.example.recsys.api.config.RecsysProperties;
import com.example.recsys.api.domain.ScoredItem;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * model-server(Python FastAPI) 실시간 재랭킹 호출.
 *
 * 왜 모델 서빙을 별도 서버로 떼나?
 *  - 모델 코드는 Python 생태계(학습 코드, 라이브러리)와 같은 언어로 두는 게 자연스럽다. 학습-서빙 코드 불일치를 줄인다.
 *  - 자원 특성이 다르다: 추천 API 는 I/O 위주, 모델 추론은 CPU/GPU 위주 → 따로 스케일링.
 *  - 모델 배포 주기가 API 배포와 독립적이다.
 * 대가: 네트워크 홉 하나가 늘고, 그 서버가 죽을 수 있다. 그래서
 *  ① 짧은 타임아웃(100ms) — 추천 API 전체 지연 예산 안에서만 기다린다
 *  ② 서킷브레이커 — 죽은 서버를 매번 100ms 씩 기다리지 않는다
 *  ③ 실패하면 배치 후보 순서 그대로 (재랭킹은 "더 좋게" 일 뿐 필수가 아니다)
 */
@Component
public class ModelServerClient {

    /**
     * @param versionMismatch model-server 가 요청한 버전 파일이 없어 다른 버전(CURRENT)의 벡터로 계산했다.
     *                        재랭킹은 됐지만 "후보는 v2, 벡터는 v1" 상태라 실험 해석 시 걸러 봐야 한다.
     */
    public record RerankResult(List<ScoredItem> items, boolean applied, String reason, String modelVersion, boolean versionMismatch) {
        public RerankResult(List<ScoredItem> items, boolean applied, String reason, String modelVersion) {
            this(items, applied, reason, modelVersion, false);
        }

        static RerankResult skipped(List<ScoredItem> items, String reason) {
            return new RerankResult(items, false, reason, null, false);
        }
    }

    record Candidate(long itemId, double score) {}

    record Request(long userId, String modelVersion, List<Long> recentItems, List<Candidate> candidates) {}

    record ResponseItem(long itemId, double score) {}

    record Response(String modelVersion, Boolean versionMismatch, List<ResponseItem> items) {
        Response(String modelVersion, List<ResponseItem> items) {
            this(modelVersion, false, items);
        }
    }

    private final RecsysProperties.ModelServer cfg;
    private final RestClient client;
    private final CircuitBreaker cb;
    private final MeterRegistry meters;

    public ModelServerClient(RecsysProperties props, RestClient.Builder builder, CircuitBreakerRegistry cbRegistry, MeterRegistry meters) {
        this.cfg = props.modelServer();
        long timeout = cfg == null ? 100 : cfg.timeoutMs();
        // HTTP/1.1 고정: JDK 클라이언트는 기본으로 h2c 업그레이드를 시도해 첫 요청이 느려질 수 있다
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(timeout)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(timeout));
        this.client = builder.clone().requestFactory(factory)
                .baseUrl(cfg == null || cfg.baseUrl() == null ? "http://localhost:8090" : cfg.baseUrl()).build();
        this.cb = cbRegistry.circuitBreaker("modelServer");
        this.meters = meters;
    }

    public boolean enabled() {
        return cfg != null && cfg.enabled();
    }

    public RerankResult rerank(long userId, String modelVersion, List<ScoredItem> candidates, List<Long> recentItems) {
        if (!enabled()) return RerankResult.skipped(candidates, "DISABLED");
        if (candidates.isEmpty()) return RerankResult.skipped(candidates, "NO_CANDIDATES");
        List<ScoredItem> head = candidates.subList(0, Math.min(cfg.maxCandidates(), candidates.size()));
        List<ScoredItem> tail = candidates.subList(head.size(), candidates.size());

        Timer.Sample sample = Timer.start(meters);
        String outcome = "success";
        try {
            Response res = cb.executeSupplier(() -> client.post().uri("/v1/rerank").contentType(MediaType.APPLICATION_JSON)
                    .body(new Request(userId, modelVersion, recentItems, head.stream().map(s -> new Candidate(s.itemId(), s.score())).toList()))
                    .retrieve().body(Response.class));
            // 모델이 없는 model-server 는 200 + modelVersion=null + 배치 순서 그대로를 준다 (4단계 리뷰 #2).
            // 이걸 성공으로 세면 "재랭킹 안 됐는데 applied=true, outcome=success" 가 되어 실험 해석과 장애 감지가 틀어진다.
            if (res != null && res.modelVersion() == null) {
                outcome = "no_model";
                return RerankResult.skipped(candidates, "NO_MODEL");
            }
            List<ScoredItem> merged = merge(head, tail, res);
            if (merged == null) {
                outcome = "invalid_response";
                return RerankResult.skipped(candidates, "INVALID_RESPONSE");
            }
            boolean mismatch = Boolean.TRUE.equals(res.versionMismatch());
            if (mismatch) outcome = "version_mismatch";
            return new RerankResult(merged, true, null, res.modelVersion(), mismatch);
        } catch (CallNotPermittedException e) {
            outcome = "circuit_open";
            return RerankResult.skipped(candidates, "CIRCUIT_OPEN");
        } catch (ResourceAccessException e) {
            // 연결 거부(서버 다운) / 타임아웃
            outcome = isTimeout(e) ? "timeout" : "unavailable";
            return RerankResult.skipped(candidates, outcome.toUpperCase());
        } catch (Exception e) {
            outcome = "error";
            return RerankResult.skipped(candidates, "ERROR");
        } finally {
            sample.stop(meters.timer("recsys.model_server.latency"));
            meters.counter("recsys.model_server.calls", "outcome", outcome).increment();
        }
    }

    /** 모델 서버가 준 순서로 head 를 재배열. 모르는 상품이 섞여 있으면 응답 전체를 버린다 (신뢰할 수 없는 응답). */
    static List<ScoredItem> merge(List<ScoredItem> head, List<ScoredItem> tail, Response res) {
        if (res == null || res.items() == null) return null;
        Map<Long, ScoredItem> byId = new HashMap<>();
        head.forEach(s -> byId.put(s.itemId(), s));
        Set<Long> seen = new LinkedHashSet<>();
        List<ScoredItem> out = new ArrayList<>();
        for (ResponseItem r : res.items()) {
            if (!byId.containsKey(r.itemId())) return null;
            if (seen.add(r.itemId())) out.add(new ScoredItem(r.itemId(), r.score()));
        }
        for (ScoredItem s : head) if (!seen.contains(s.itemId())) out.add(s); // 모델 서버가 빠뜨린 후보는 뒤에
        out.addAll(tail);
        return out;
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof java.net.SocketTimeoutException) return true;
        }
        return false;
    }

    public String circuitState() {
        return cb.getState().name();
    }
}

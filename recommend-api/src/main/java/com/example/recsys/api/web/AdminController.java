package com.example.recsys.api.web;

import com.example.recsys.api.model.ActiveModelHolder;
import com.example.recsys.api.ops.RecMetrics;
import com.example.recsys.api.repository.ChaosMonkey;
import com.example.recsys.api.repository.ServingRepository;
import com.example.recsys.api.service.RecCaches;
import com.example.recsys.api.service.RecommendationService;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 운영용 엔드포인트. 실무에서는 사내망/인증 뒤에 둔다 (여기선 학습용이라 열어 둠).
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final ActiveModelHolder holder;
    private final ServingRepository repository;
    private final RecCaches caches;
    private final RecMetrics metrics;
    private final RecommendationService recommendations;
    private final CircuitBreakerRegistry cbRegistry;
    private final ChaosMonkey chaos;
    private final com.example.recsys.api.config.ServingConfigHolder config;
    private final com.example.recsys.api.realtime.RealtimeStore realtime;
    private final com.example.recsys.api.service.ModelServerClient modelServer;

    public AdminController(ActiveModelHolder holder, ServingRepository repository, RecCaches caches, RecMetrics metrics,
                           RecommendationService recommendations, CircuitBreakerRegistry cbRegistry, ChaosMonkey chaos,
                           com.example.recsys.api.config.ServingConfigHolder config,
                           com.example.recsys.api.realtime.RealtimeStore realtime,
                           com.example.recsys.api.service.ModelServerClient modelServer) {
        this.config = config;
        this.realtime = realtime;
        this.modelServer = modelServer;
        this.holder = holder;
        this.repository = repository;
        this.caches = caches;
        this.metrics = metrics;
        this.recommendations = recommendations;
        this.cbRegistry = cbRegistry;
        this.chaos = chaos;
    }

    /** 이 서버가 메모리에 들고 있는 버전 vs DB 포인터 vs 버전 이력 */
    @GetMapping("/model")
    public Map<String, Object> model() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("serving", holder.current().map(s -> Map.of("version", s.version(), "loadedAt", s.loadedAt().toString(),
                "popularItems", s.popular().size())).orElse(null));
        m.put("dbPointer", repository.findActivePointer().orElse(null));
        m.put("versions", repository.findModelVersions(10));
        return m;
    }

    /** 폴링 주기를 기다리지 않고 즉시 버전 확인 */
    @PostMapping("/model/refresh")
    public Map<String, Object> refresh() {
        boolean changed = holder.refresh();
        return Map.of("changed", changed, "version", holder.current().map(s -> s.version()).orElse("none"));
    }

    @GetMapping("/cache")
    public Map<String, Object> cache() {
        return caches.stats();
    }

    @PostMapping("/cache/invalidate")
    public Map<String, Object> invalidate() {
        caches.invalidateAll();
        return Map.of("invalidated", true);
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>(metrics.summary());
        var cb = cbRegistry.circuitBreaker("servingDb");
        m.put("circuitBreaker", Map.of("state", cb.getState().name(),
                "failureRate", cb.getMetrics().getFailureRate(), "slowCallRate", cb.getMetrics().getSlowCallRate()));
        Map<String, Object> deps = new LinkedHashMap<>();
        deps.put("modelServer", Map.of("enabled", modelServer.enabled(), "circuit", modelServer.circuitState()));
        deps.put("redis", Map.of("backend", realtime.backend(), "circuit", cbRegistry.circuitBreaker("redis").getState().name()));
        deps.put("adminConsole", Map.of("source", config.current().source(), "configVersion", config.current().configVersion(),
                "lastRefreshFailed", config.lastRefreshFailed()));
        m.put("dependencies", deps);
        return m;
    }

    /** 지금 적용 중인 운영 설정 (admin-console 에서 받은 것 또는 기본값) */
    @GetMapping("/serving-config")
    public Object servingConfig() {
        var c = config.current();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source", c.source());
        m.put("configVersion", c.configVersion());
        m.put("loadedAt", c.loadedAt().toString());
        m.put("slots", c.slots().values());
        m.put("campaigns", c.campaigns());
        return m;
    }

    @PostMapping("/serving-config/refresh")
    public Map<String, Object> refreshServingConfig() {
        boolean changed = config.refresh();
        return Map.of("changed", changed, "configVersion", config.current().configVersion(), "source", config.current().source());
    }

    /** 실시간 저장소 들여다보기 (디버깅) */
    @GetMapping("/realtime")
    public Map<String, Object> realtime(@RequestParam long userId) {
        return Map.of("backend", realtime.backend(), "recentItems", realtime.recentItems(userId, 20),
                "todayImpressions", realtime.todayImpressions(userId));
    }

    /** 이 유저는 어느 실험 그룹인가 (CS 문의 대응, 디버깅) */
    @GetMapping("/experiment")
    public Object experiment(@RequestParam long userId) {
        return recommendations.assignment(userId);
    }

    /** 장애 주입. 예) POST /admin/chaos?failureRate=1.0  → 추천 DB 조회가 전부 실패 → 서킷 OPEN → 인기도 fallback */
    @PostMapping("/chaos")
    public Map<String, Object> chaos(@RequestParam(defaultValue = "0") double failureRate,
                                     @RequestParam(defaultValue = "0") long latencyMs) {
        if (!chaos.enabled()) throw ApiException.notFound("CHAOS_DISABLED", "recsys.chaos.enabled=false");
        chaos.configure(failureRate, latencyMs);
        return Map.of("failureRate", chaos.failureRate(), "latencyMs", chaos.latencyMs());
    }
}

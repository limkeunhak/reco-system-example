package com.example.recsys.api.service;

import com.example.recsys.api.config.ServingConfig;
import com.example.recsys.api.config.ServingConfigHolder;
import com.example.recsys.api.domain.FallbackReason;
import com.example.recsys.api.domain.ScoredItem;
import com.example.recsys.api.domain.UserProfile;
import com.example.recsys.api.experiment.Assignment;
import com.example.recsys.api.model.ActiveModelHolder;
import com.example.recsys.api.model.ModelSnapshot;
import com.example.recsys.api.ops.RecMetrics;
import com.example.recsys.api.realtime.RealtimeStore;
import com.example.recsys.api.repository.ServingRepository;
import com.example.recsys.api.web.ApiException;
import com.example.recsys.api.web.RequestIdFilter;
import com.example.recsys.api.web.dto.RecommendationResponse;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 유저 추천 서빙 로직.
 *
 * <pre>
 *  0. 운영 설정 스냅샷 (슬롯 정책, 캠페인, 실험)        … ServingConfigHolder (admin-console 폴링)
 *  1. 알고리즘 결정: 슬롯 전략이 EXPERIMENT 면 실험 배정(해시), 아니면 슬롯 고정 알고리즘
 *  2. 후보 조회: L1 Caffeine → L2 Redis → 서킷브레이커 → DB. 실패하면 빈 후보 + fallback 사유
 *  3. 실시간 재랭킹: model-server (최근 행동 반영). 실패/타임아웃이면 배치 순서 그대로
 *  4. 캠페인 부스트 → 필터(+캠페인 제외, 노출 빈도 제한) → 다양성 → 인기도로 채우기 → 캠페인 고정 노출
 *  5. 메트릭/로그 기록 후 응답
 * </pre>
 * 원칙: 추천 API 는 "틀린 추천" 보다 "응답 없음" 이 훨씬 나쁘다. 어떤 의존 시스템이 죽어도 인기 목록으로라도 응답한다.
 * DB(서킷), model-server(타임아웃+서킷), Redis(fail-open), admin-console(마지막 설정 유지) 모두 같은 원칙이다.
 */
@Service
public class RecommendationService {

    private static final Logger log = LoggerFactory.getLogger(RecommendationService.class);
    private static final String POPULARITY = "popularity";

    private final ServingConfigHolder config;
    private final ActiveModelHolder holder;
    private final CatalogService catalog;
    private final ServingRepository repository;
    private final RecCaches caches;
    private final CircuitBreaker circuitBreaker;
    private final RecMetrics metrics;
    private final RealtimeStore realtime;
    private final ModelServerClient modelServer;
    private final int recentSize;

    public RecommendationService(ServingConfigHolder config, ActiveModelHolder holder, CatalogService catalog,
                                 ServingRepository repository, RecCaches caches, CircuitBreakerRegistry cbRegistry,
                                 RecMetrics metrics, RealtimeStore realtime, ModelServerClient modelServer,
                                 com.example.recsys.api.config.RecsysProperties props) {
        this.config = config;
        this.holder = holder;
        this.catalog = catalog;
        this.repository = repository;
        this.caches = caches;
        this.circuitBreaker = cbRegistry.circuitBreaker("servingDb");
        this.metrics = metrics;
        this.realtime = realtime;
        this.modelServer = modelServer;
        this.recentSize = props.redis() == null ? 10 : Math.min(10, props.redis().recentSize());
    }

    public Assignment assignment(long userId) {
        return config.current().assigner().assign(userId);
    }

    /** @param sizeParam null 이면 슬롯 기본 개수 */
    public RecommendationResponse recommend(long userId, String slotId, Integer sizeParam) {
        long t0 = System.nanoTime();
        String requestId = RequestIdFilter.current();
        // 설정 스냅샷은 요청당 한 번만 읽고, 검증과 사용을 같은 스냅샷으로 한다 (4단계 리뷰 #8).
        // 예전엔 컨트롤러가 config.current() 로 슬롯을 확인하고 여기서 다시 읽어서, 그 사이 설정이 바뀌면 slot == null → NPE(500) 였다.
        ServingConfigHolder.Effective cfg = config.current();
        ServingConfig.Slot slot = cfg.slot(slotId);
        if (slot == null) {
            throw ApiException.badRequest("UNKNOWN_SLOT", "알 수 없는 slot: " + slotId + " (가능: " + new java.util.TreeSet<>(cfg.slots().keySet()) + ")");
        }
        int size = sizeParam != null ? sizeParam : slot.defaultSize();
        Assignment a = resolveAlgorithm(cfg, slot, userId);
        ModelSnapshot snap = holder.current().orElse(null);

        if (!slot.enabled()) {
            return finish(t0, empty(requestId, userId, slotId, snap, a, FallbackReason.SLOT_DISABLED, cfg), 0);
        }
        if (snap == null) {
            return finish(t0, empty(requestId, userId, slotId, null, a, FallbackReason.NO_ACTIVE_MODEL, cfg), 0);
        }

        // 2. 후보
        FallbackReason reason = null;
        List<ScoredItem> candidates;
        if (POPULARITY.equals(a.algorithm())) {
            candidates = snap.popular(); // 인기도가 "의도된" 알고리즘이면 fallback 아님
        } else {
            String key = snap.version() + ":" + a.algorithm() + ":" + userId;
            try {
                candidates = caches.candidates().get(key, k -> realtime.getCachedCandidates(k).orElseGet(() -> {
                    List<ScoredItem> fromDb = protect(() -> repository.findCandidates(snap.version(), a.algorithm(), userId));
                    realtime.putCachedCandidates(k, fromDb);
                    return fromDb;
                }));
                if (candidates.isEmpty()) reason = FallbackReason.NO_CANDIDATES; // cold-start 유저
            } catch (CallNotPermittedException e) {
                reason = FallbackReason.CIRCUIT_OPEN;
                candidates = List.of();
            } catch (Exception e) {
                log.warn("후보 조회 실패 userId={} : {}", userId, e.toString());
                reason = FallbackReason.DB_ERROR;
                candidates = List.of();
            }
        }

        // 3. 실시간 재랭킹. 실험 대조군(popularity)은 재랭킹하지 않는다: 대조군에 개인화가 섞이면 실험 비교가 무의미해진다
        List<Long> recent = List.of();
        ModelServerClient.RerankResult rr;
        if (!slot.rerankEnabled()) {
            rr = new ModelServerClient.RerankResult(candidates, false, "DISABLED", null);
        } else if (POPULARITY.equals(a.algorithm())) {
            rr = new ModelServerClient.RerankResult(candidates, false, "CONTROL_GROUP", null);
        } else {
            recent = realtime.recentItems(userId, recentSize);
            rr = modelServer.rerank(userId, snap.version(), candidates, recent);
        }
        candidates = rr.items();

        // 4. 캠페인 + 필터
        UserProfile profile = profile(userId);
        CampaignRules.Plan plan = CampaignRules.plan(cfg.campaigns(), slotId, profile, LocalDateTime.now());
        candidates = CampaignRules.applyBoosts(candidates, plan);

        // 보유 상품: 조회 실패 시 필터 없이 진행 (fail-open). 막아버리면(fail-close) 추천 전체가 죽는다.
        // 단, 조용히 넘기지 않는다 (1단계 리뷰 #8): 이 동안 이미 산 1회성 상품이 다시 노출될 수 있으므로 로그 + 메트릭으로 감지한다.
        Set<Long> owned;
        try {
            owned = caches.owned().get(userId, k -> protect(() -> repository.findOwnedItems(userId)));
        } catch (Exception e) {
            metrics.failOpen("owned_items", e);
            log.warn("보유 상품 조회 실패 → 보유 필터 없이 진행 (fail-open) userId={} : {}", userId, e.toString());
            owned = Set.of();
        }
        Set<Long> exclude = new HashSet<>(plan.blocked());
        if (slot.frequencyCap() > 0) {
            // 노출 빈도 제한: 오늘 이미 N번 보여준 상품은 뺀다 ("또 이거야?" 피로도 방지). 횟수는 서버 간 공유(Redis)
            realtime.todayImpressions(userId).forEach((item, n) -> { if (n >= slot.frequencyCap()) exclude.add(item); });
        }

        var result = CandidatePostProcessor.process(candidates, a.algorithm(), snap.popular(), POPULARITY,
                catalog.snapshot(), owned, exclude, slot.policy(), size);
        var items = CampaignRules.applyPins(result.items(), plan, catalog.snapshot(), owned, slot.policy(), size);

        // "인기도로 채웠다" 는 최종 목록 기준으로 판정한다 (4단계 리뷰 #10): PIN 이 보충된 인기 상품을 밀어냈으면 fallback 이 아니다.
        if (reason == null && !POPULARITY.equals(a.algorithm()) && items.stream().anyMatch(i -> POPULARITY.equals(i.source()))) {
            reason = FallbackReason.INSUFFICIENT_CANDIDATES;
        }
        var res = new RecommendationResponse(requestId, userId, slotId, snap.version(), a, reason != null,
                reason == null ? null : reason.name(), items,
                new RecommendationResponse.Rerank(rr.applied(), rr.reason(), rr.modelVersion(), recent.size(), rr.versionMismatch()),
                plan.matchedCampaigns(), cfg.configVersion(), Instant.now());
        if (!result.filtered().isEmpty()) log.debug("필터 제외 {}", result.filtered());
        return finish(t0, res, (int) items.stream().filter(i -> POPULARITY.equals(i.source())).count());
    }

    /** 슬롯이 고정 알고리즘이면 실험 배정을 덮어쓴다 (예: 결제 직후 = item_cf 고정). 실험 그룹 대신 slot_strategy 로 기록 */
    private static Assignment resolveAlgorithm(ServingConfigHolder.Effective cfg, ServingConfig.Slot slot, long userId) {
        Assignment a = cfg.assigner().assign(userId);
        if (ServingConfig.STRATEGY_EXPERIMENT.equals(slot.strategy())) return a;
        return new Assignment(a.experiment(), "slot_strategy", slot.strategy(), a.bucket());
    }

    private UserProfile profile(long userId) {
        try {
            Optional<UserProfile> p = caches.profiles().get(userId, k -> protect(() -> repository.findUserProfile(userId)));
            return p.orElse(null);
        } catch (Exception e) {
            metrics.failOpen("user_profile", e);
            return null; // 모르면 대상 조건 있는 캠페인은 적용 안 함
        }
    }

    private static RecommendationResponse empty(String requestId, long userId, String slotId, ModelSnapshot snap, Assignment a,
                                                FallbackReason reason, ServingConfigHolder.Effective cfg) {
        return new RecommendationResponse(requestId, userId, slotId, snap == null ? null : snap.version(), a, true, reason.name(),
                List.of(), new RecommendationResponse.Rerank(false, "NOT_RUN", null, 0, false), List.of(), cfg.configVersion(), Instant.now());
    }

    /** DB 호출을 서킷브레이커로 감싼다. OPEN 상태면 DB 를 부르지 않고 즉시 CallNotPermittedException. */
    private <T> T protect(Supplier<T> call) {
        return circuitBreaker.executeSupplier(call);
    }

    private RecommendationResponse finish(long t0, RecommendationResponse r, int filled) {
        long nanos = System.nanoTime() - t0;
        metrics.recordRequest("recommendations", r.slot(), r.experiment().group(), r.experiment().algorithm(),
                r.fallback(), r.fallbackReason(), nanos);
        // 구조화 로그 = 서빙 로그. 실무에선 이게 Kafka 로 가서 "무엇을 노출했나" 의 근거 데이터가 된다.
        log.atInfo()
                .addKeyValue("event", "recommendation_served")
                .addKeyValue("userId", r.userId()).addKeyValue("slot", r.slot())
                .addKeyValue("modelVersion", r.modelVersion())
                .addKeyValue("experimentGroup", r.experiment().group()).addKeyValue("algorithm", r.experiment().algorithm())
                .addKeyValue("fallback", r.fallback()).addKeyValue("fallbackReason", r.fallbackReason())
                .addKeyValue("rerankApplied", r.rerank().applied()).addKeyValue("rerankReason", r.rerank().reason())
                .addKeyValue("campaigns", r.matchedCampaigns()).addKeyValue("configVersion", r.configVersion())
                .addKeyValue("itemCount", r.items().size()).addKeyValue("filledFromPopular", filled)
                .addKeyValue("latencyMs", nanos / 1_000_000.0)
                .log("served userId={} group={} items={} fallback={} rerank={}", r.userId(), r.experiment().group(), r.items().size(),
                        r.fallback() ? r.fallbackReason() : "no", r.rerank().applied() ? "yes" : r.rerank().reason());
        return r;
    }
}

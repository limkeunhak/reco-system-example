package com.example.recsys.api.service;

import com.example.recsys.api.config.RecsysProperties.SlotPolicy;
import com.example.recsys.api.domain.FallbackReason;
import com.example.recsys.api.domain.Item;
import com.example.recsys.api.domain.ScoredItem;
import com.example.recsys.api.model.ActiveModelHolder;
import com.example.recsys.api.model.ModelSnapshot;
import com.example.recsys.api.ops.RecMetrics;
import com.example.recsys.api.repository.ServingRepository;
import com.example.recsys.api.web.ApiException;
import com.example.recsys.api.web.RequestIdFilter;
import com.example.recsys.api.web.dto.SimilarItemsResponse;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 연관 상품 ("이 상품을 산 유저가 함께 산 상품"). 유사도가 없으면 같은 카테고리 인기 상품으로 채운다. */
@Service
public class SimilarItemService {

    private static final SlotPolicy NO_POLICY = new SlotPolicy(List.of(), 0);

    private final ActiveModelHolder holder;
    private final CatalogService catalog;
    private final ServingRepository repository;
    private final RecCaches caches;
    private final CircuitBreaker circuitBreaker;
    private final RecMetrics metrics;

    public SimilarItemService(ActiveModelHolder holder, CatalogService catalog, ServingRepository repository,
                              RecCaches caches, CircuitBreakerRegistry cbRegistry, RecMetrics metrics) {
        this.holder = holder;
        this.catalog = catalog;
        this.repository = repository;
        this.caches = caches;
        this.circuitBreaker = cbRegistry.circuitBreaker("servingDb");
        this.metrics = metrics;
    }

    public SimilarItemsResponse similar(long itemId, int size) {
        long t0 = System.nanoTime();
        Item base = catalog.find(itemId).orElseThrow(() -> ApiException.notFound("ITEM_NOT_FOUND", "상품을 찾을 수 없습니다: " + itemId));
        ModelSnapshot snap = holder.current().orElse(null);
        String requestId = RequestIdFilter.current();
        if (snap == null) {
            return done(t0, new SimilarItemsResponse(requestId, itemId, null, true, FallbackReason.NO_ACTIVE_MODEL.name(), List.of(), Instant.now()));
        }

        FallbackReason reason = null;
        List<ScoredItem> sims;
        try {
            sims = caches.similar().get(snap.version() + "|" + itemId,
                    k -> circuitBreaker.executeSupplier(() -> repository.findSimilar(snap.version(), itemId)));
            if (sims.isEmpty()) reason = FallbackReason.NO_CANDIDATES; // 신상품 = 아이템 cold-start
        } catch (CallNotPermittedException e) {
            reason = FallbackReason.CIRCUIT_OPEN;
            sims = List.of();
        } catch (Exception e) {
            metrics.failOpen("similar_items", e);
            org.slf4j.LoggerFactory.getLogger(SimilarItemService.class)
                    .warn("연관 상품 조회 실패 → 같은 카테고리 인기 상품으로 대체 itemId={} : {}", itemId, e.toString());
            reason = FallbackReason.DB_ERROR;
            sims = List.of();
        }

        // fallback: 같은 카테고리 인기 상품을 앞에, 나머지 인기 상품을 뒤에
        var cat = catalog.snapshot();
        List<ScoredItem> sameCategoryFirst = snap.popular().stream()
                .sorted(java.util.Comparator.comparingInt((ScoredItem s) -> isSameCategory(cat.get(s.itemId()), base) ? 0 : 1)) // 안정 정렬: 인기 순서 유지
                .toList();
        var result = CandidatePostProcessor.process(sims, "similar", sameCategoryFirst, "popularity",
                cat, Set.of(), Set.of(itemId), NO_POLICY, size);
        if (reason == null && result.fromFallback() > 0) reason = FallbackReason.INSUFFICIENT_CANDIDATES;
        return done(t0, new SimilarItemsResponse(requestId, itemId, snap.version(), reason != null,
                reason == null ? null : reason.name(), result.items(), Instant.now()));
    }

    private static boolean isSameCategory(Item i, Item base) {
        return i != null && i.category().equals(base.category());
    }

    private SimilarItemsResponse done(long t0, SimilarItemsResponse r) {
        metrics.recordRequest("similar", "item_detail", "none", "item_cf", r.fallback(), r.fallbackReason(), System.nanoTime() - t0);
        return r;
    }
}

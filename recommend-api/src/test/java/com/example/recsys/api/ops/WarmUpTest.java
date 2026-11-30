package com.example.recsys.api.ops;

import com.example.recsys.api.config.ServingConfig;
import com.example.recsys.api.config.ServingConfigHolder;
import com.example.recsys.api.domain.ScoredItem;
import com.example.recsys.api.experiment.ExperimentAssigner;
import com.example.recsys.api.model.ActiveModelHolder;
import com.example.recsys.api.model.ModelSnapshot;
import com.example.recsys.api.service.CatalogService;
import com.example.recsys.api.service.RecommendationService;
import com.example.recsys.api.service.SimilarItemService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 4단계 리뷰 #4 회귀: 다른 리스너 순서에 기대지 않고 로드를 먼저 보장, 워밍업 중 열린 서킷은 닫고 끝낸다 */
class WarmUpTest {

    @Test
    void loadsStateFirstAndResetsCircuitsOpenedDuringWarmUp() {
        ActiveModelHolder holder = mock(ActiveModelHolder.class);
        ServingConfigHolder config = mock(ServingConfigHolder.class);
        RecommendationService recs = mock(RecommendationService.class);
        SimilarItemService similar = mock(SimilarItemService.class);
        CatalogService catalog = mock(CatalogService.class);
        CircuitBreakerRegistry cbs = CircuitBreakerRegistry.ofDefaults();

        when(catalog.isEmpty()).thenReturn(true);
        when(holder.current()).thenReturn(Optional.of(new ModelSnapshot("v1", List.of(new ScoredItem(1, 1)), Instant.now())));
        var slot = new ServingConfig.Slot("shop_main", "s", 10, 3, List.of(), "EXPERIMENT", true, 0, true);
        var eff = new ServingConfigHolder.Effective("defaults", "x", Instant.now(), Map.of("shop_main", slot), List.of(),
                new ExperimentAssigner(new com.example.recsys.api.config.RecsysProperties.Experiment("e", "s",
                        List.of(new com.example.recsys.api.config.RecsysProperties.Experiment.Group("g", "item_cf", 0, 99)))));
        when(config.current()).thenReturn(eff);
        // 워밍업 중 model-server 가 실패해 서킷이 열렸다고 가정
        when(recs.recommend(anyLong(), anyString(), any())).thenAnswer(inv -> {
            cbs.circuitBreaker("modelServer").transitionToOpenState();
            return null;
        });

        new WarmUp(holder, config, recs, similar, catalog, cbs, 2, new long[]{1, 2}).warmUp();

        InOrder order = inOrder(config, catalog, holder, recs);
        order.verify(config).refresh();
        order.verify(catalog).refresh();
        order.verify(holder).refresh();
        order.verify(recs).recommend(anyLong(), anyString(), any());
        assertThat(cbs.circuitBreaker("modelServer").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }
}

package com.example.recsys.api.ops;

import com.example.recsys.api.domain.ScoredItem;
import com.example.recsys.api.model.ActiveModelHolder;
import com.example.recsys.api.model.ModelSnapshot;
import com.example.recsys.api.service.CatalogService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 리뷰 #1 회귀: 모델이 있어도 카탈로그가 비어 있으면 트래픽을 받으면 안 된다 (readiness OUT_OF_SERVICE) */
class ModelHealthIndicatorTest {

    @Test
    void outOfServiceWhenCatalogEmptyEvenIfModelLoaded() {
        ActiveModelHolder holder = mock(ActiveModelHolder.class);
        CatalogService catalog = mock(CatalogService.class);
        when(holder.current()).thenReturn(Optional.of(new ModelSnapshot("v1", List.of(new ScoredItem(1, 1.0)), Instant.now())));

        when(catalog.isEmpty()).thenReturn(true);
        assertThat(new ModelHealthIndicator(holder, catalog).health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);

        when(catalog.isEmpty()).thenReturn(false);
        assertThat(new ModelHealthIndicator(holder, catalog).health().getStatus()).isEqualTo(Status.UP);

        when(holder.current()).thenReturn(Optional.empty());
        assertThat(new ModelHealthIndicator(holder, catalog).health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
    }
}

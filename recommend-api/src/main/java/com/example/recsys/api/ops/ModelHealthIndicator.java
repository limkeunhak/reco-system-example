package com.example.recsys.api.ops;

import com.example.recsys.api.model.ActiveModelHolder;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * /actuator/health 의 recommendationModel 항목. 활성 모델이 없거나 카탈로그가 비어 있으면 OUT_OF_SERVICE (503) →
 * 로드밸런서/쿠버네티스가 이 인스턴스로 트래픽을 보내지 않게 할 수 있다.
 */
@Component("recommendationModel")
public class ModelHealthIndicator implements HealthIndicator {

    private final ActiveModelHolder holder;
    private final com.example.recsys.api.service.CatalogService catalog;

    public ModelHealthIndicator(ActiveModelHolder holder, com.example.recsys.api.service.CatalogService catalog) {
        this.holder = holder;
        this.catalog = catalog;
    }

    @Override
    public Health health() {
        // 모델이 있어도 상품 마스터가 비어 있으면 모든 후보가 걸러져 빈 응답이 나간다 → 트래픽을 받으면 안 된다
        if (catalog.isEmpty()) {
            return Health.outOfService().withDetail("reason", "상품 마스터(카탈로그) 비어 있음").build();
        }
        return holder.current()
                .map(s -> Health.up().withDetail("version", s.version()).withDetail("loadedAt", s.loadedAt().toString())
                        .withDetail("popularItems", s.popular().size()).build())
                .orElseGet(() -> Health.outOfService().withDetail("reason", "활성 모델 버전 없음").build());
    }
}

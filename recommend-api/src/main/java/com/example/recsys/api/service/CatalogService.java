package com.example.recsys.api.service;

import com.example.recsys.api.domain.Item;
import com.example.recsys.api.repository.ServingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 상품 마스터 전체를 메모리에 들고 주기적으로 갱신한다 (300개라 가능. 수십만 개면 캐시 + 개별 조회).
 * 판매 중지 같은 상태 변경은 최대 갱신 주기(60초)만큼 늦게 반영된다는 점을 기억하자.
 */
@Service
public class CatalogService {

    private static final Logger log = LoggerFactory.getLogger(CatalogService.class);
    private final ServingRepository repository;
    private final AtomicReference<Map<Long, Item>> items = new AtomicReference<>(Map.of());

    public CatalogService(ServingRepository repository) {
        this.repository = repository;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedDelayString = "${recsys.catalog.refresh-interval-ms}", initialDelayString = "${recsys.catalog.refresh-interval-ms}")
    public void scheduledRefresh() {
        refresh();
    }

    /**
     * @return 갱신 성공 여부. 실패하면 이전 데이터를 유지한다.
     * 주기 갱신(60초) 외에 모델 버전 전환 직전에도 호출된다 (ActiveModelHolder). 새 버전 후보에 신상품이 있으면
     * 카탈로그가 먼저 그 상품을 알아야 필터에서 unknown_item 으로 버려지지 않는다.
     */
    public synchronized boolean refresh() {
        try {
            items.set(repository.findAllItems().stream().collect(Collectors.toUnmodifiableMap(Item::itemId, Function.identity())));
            return true;
        } catch (Exception e) {
            log.warn("상품 마스터 갱신 실패 (이전 데이터 유지): {}", e.toString());
            return false;
        }
    }

    public boolean isEmpty() {
        return items.get().isEmpty();
    }

    public Map<Long, Item> snapshot() {
        return items.get();
    }

    public Optional<Item> find(long itemId) {
        return Optional.ofNullable(items.get().get(itemId));
    }
}

package com.example.recsys.api.model;

import com.example.recsys.api.domain.ScoredItem;
import com.example.recsys.api.ops.RecMetrics;
import com.example.recsys.api.repository.ServingRepository;
import com.example.recsys.api.service.RecCaches;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 모델 버전 핫스왑.
 *
 * <p>몇 초마다 active_model_version 을 읽어서 바뀌었으면:
 * ① 상품 마스터(카탈로그)를 먼저 갱신 — 새 버전 후보에 신상품/판매 상태 변경이 있을 수 있다
 *    (예전에는 60초 주기 갱신만 기다려서, 빈 DB 로 기동 후 첫 배포 때 최대 60초간 모든 후보가 unknown_item 으로 걸러졌다)
 * ② 새 버전의 인기 목록을 읽어 보고(데이터가 정말 있는지 = warm-up 겸 검증)
 * ③ AtomicReference 를 한 번에 교체 → 이후 요청부터 새 버전
 * ④ 캐시 비우기
 * 새 버전 로딩이 실패하면 교체하지 않고 이전 버전을 계속 서빙한다. 서버 재시작이 필요 없다.
 *
 * <p>여러 서버가 각자 폴링하므로 전환 시점이 서버마다 최대 폴링 주기만큼 어긋날 수 있다. 실무에서는 이 정도는 허용하거나,
 * 메시지(Kafka/Redis pub-sub)로 전환 신호를 브로드캐스트한다.
 */
@Component
public class ActiveModelHolder {

    private static final Logger log = LoggerFactory.getLogger(ActiveModelHolder.class);

    private final ServingRepository repository;
    private final RecCaches caches;
    private final RecMetrics metrics;
    private final com.example.recsys.api.service.CatalogService catalog;
    private final AtomicReference<ModelSnapshot> current = new AtomicReference<>();

    public ActiveModelHolder(ServingRepository repository, RecCaches caches, RecMetrics metrics,
                             com.example.recsys.api.service.CatalogService catalog) {
        this.repository = repository;
        this.caches = caches;
        this.metrics = metrics;
        this.catalog = catalog;
    }

    public Optional<ModelSnapshot> current() {
        return Optional.ofNullable(current.get());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        refresh();
    }

    @Scheduled(fixedDelayString = "${recsys.model.refresh-interval-ms}", initialDelayString = "${recsys.model.refresh-interval-ms}")
    public void scheduledRefresh() {
        refresh();
    }

    /** @return 버전이 바뀌었으면 true */
    public synchronized boolean refresh() {
        try {
            var pointer = repository.findActivePointer();
            if (pointer.isEmpty()) {
                if (current.get() == null) log.warn("활성 모델 버전이 없습니다. 파이프라인(publish)을 먼저 실행하세요. 그동안 빈 응답(fallback)을 반환합니다.");
                return false;
            }
            String version = pointer.get().version();
            ModelSnapshot old = current.get();
            if (old != null && old.version().equals(version)) return false;

            // ① 카탈로그 먼저. 실패하거나 비어 있으면 전환하지 않는다 (전환해도 전부 걸러져 빈 응답이 된다)
            if (!catalog.refresh() || catalog.isEmpty()) {
                log.error("상품 마스터를 읽지 못해(또는 비어 있어) 버전 {} 으로 전환하지 않습니다", version);
                return false;
            }
            List<ScoredItem> popular = repository.findPopular(version);
            if (popular.isEmpty()) {
                log.error("버전 {} 의 인기 목록이 비어 있어 전환하지 않습니다 (현재 {} 유지)", version, old == null ? null : old.version());
                return false;
            }
            current.set(new ModelSnapshot(version, List.copyOf(popular), Instant.now()));
            caches.invalidateAll();
            metrics.modelSwapped();
            log.atInfo().addKeyValue("event", "model_swap").addKeyValue("from", old == null ? null : old.version())
                    .addKeyValue("to", version).log("모델 버전 전환: {} → {} (인기 목록 {}개 로드, 캐시 비움)",
                            old == null ? null : old.version(), version, popular.size());
            return true;
        } catch (Exception e) {
            // DB 장애 중에도 기존 스냅샷으로 계속 서빙한다
            log.warn("모델 버전 확인 실패 (현재 버전 유지): {}", e.toString());
            return false;
        }
    }
}

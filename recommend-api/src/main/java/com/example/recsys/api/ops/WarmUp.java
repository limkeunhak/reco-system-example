package com.example.recsys.api.ops;

import com.example.recsys.api.config.ServingConfigHolder;
import com.example.recsys.api.model.ActiveModelHolder;
import com.example.recsys.api.service.RecommendationService;
import com.example.recsys.api.service.SimilarItemService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 워밍업: 트래픽을 받기 전에 추천 경로를 몇 번 미리 태운다.
 *
 * <p>왜 필요한가 (3단계 E2E 에서 실제로 겪은 문제): 기동 직후 첫 요청은 JIT 컴파일 전 코드, model-server·Redis·DB 첫 연결,
 * 클래스 로딩이 겹쳐 700ms 넘게 걸렸다. 호출자(sample-shop 게임 서버)의 타임아웃은 300ms 라서 배포 직후 첫 유저들이
 * "추천 서버 응답 없음" 기본 진열을 봤다. 서버를 여러 대 롤링 배포하면 배포 때마다 이런 구간이 생긴다.
 *
 * <p>ApplicationReadyEvent 리스너는 Spring Boot 가 readiness 를 ACCEPTING_TRAFFIC 으로 바꾸기 전에 같은 스레드에서 실행된다.
 * 그래서 여기서 워밍업을 끝내면 로드밸런서(쿠버네티스 readiness probe)는 워밍업이 끝난 뒤에야 트래픽을 보낸다.
 * 실행 순서 (4단계 리뷰 #4): 같은 ApplicationReadyEvent 를 듣는 모델/설정/카탈로그 리스너와 우선순위가 같아(LOWEST) 순서가 보장되지 않았다.
 * 그래서 다른 리스너 순서에 기대지 않고 워밍업 진입 시 필요한 로드(설정 → 카탈로그 → 모델)를 직접 호출한다 (모두 멱등).
 * 워밍업 중 model-server/Redis/DB 가 실패해 서킷이 열렸다면, 실제 트래픽 전에 서킷을 닫아 둔다 (워밍업 실패가 첫 유저의 재랭킹을 막지 않게).
 *
 * <p>워밍업 요청도 메트릭·서빙 로그에 남는다 (userId = warm-up-user-ids). 이벤트는 보내지 않으므로 학습 데이터에는 섞이지 않는다.
 */
@Component
public class WarmUp {

    private static final Logger log = LoggerFactory.getLogger(WarmUp.class);

    private final ActiveModelHolder holder;
    private final ServingConfigHolder config;
    private final RecommendationService recommendations;
    private final SimilarItemService similar;
    private final com.example.recsys.api.service.CatalogService catalog;
    private final io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;
    private final int rounds;
    private final long[] userIds;

    public WarmUp(ActiveModelHolder holder, ServingConfigHolder config, RecommendationService recommendations,
                  SimilarItemService similar, com.example.recsys.api.service.CatalogService catalog,
                  io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers,
                  @Value("${recsys.warm-up.rounds:20}") int rounds,
                  @Value("${recsys.warm-up.user-ids:1,2,3,4,5,6,7,8}") long[] userIds) {
        this.holder = holder;
        this.config = config;
        this.recommendations = recommendations;
        this.similar = similar;
        this.catalog = catalog;
        this.circuitBreakers = circuitBreakers;
        this.rounds = rounds;
        this.userIds = userIds;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order // 가장 마지막 (모델/설정/카탈로그 로드 후)
    public void warmUp() {
        if (rounds <= 0) return;
        // 다른 리스너가 먼저 돌았는지와 상관없이 필요한 상태를 직접 준비한다 (멱등 호출)
        config.refresh();
        if (catalog.isEmpty()) catalog.refresh();
        holder.refresh();
        var snap = holder.current();
        if (snap.isEmpty()) {
            log.info("워밍업 생략: 활성 모델 없음");
            return;
        }
        long t0 = System.nanoTime();
        long first = -1, last = -1;
        int recCalls = 0, simCalls = 0;
        for (int r = 0; r < rounds; r++) {
            for (long u : userIds) {
                long s = System.nanoTime();
                try {
                    for (String slot : config.current().slots().keySet()) {
                        recommendations.recommend(u, slot, null);
                        recCalls++;
                    }
                    if (!snap.get().popular().isEmpty()) {
                        similar.similar(snap.get().popular().get(0).itemId(), 6);
                        simCalls++;
                    }
                } catch (Exception e) {
                    log.debug("워밍업 요청 실패 (무시): {}", e.toString());
                }
                long ms = (System.nanoTime() - s) / 1_000_000;
                if (first < 0) first = ms;
                last = ms;
            }
        }
        // 워밍업 중 연 서킷은 닫아 둔다 (실제 장애라면 첫 실제 요청들에서 다시 열린다)
        for (String name : java.util.List.of("modelServer", "redis", "servingDb")) {
            var cb = circuitBreakers.circuitBreaker(name);
            if (cb.getState() != io.github.resilience4j.circuitbreaker.CircuitBreaker.State.CLOSED) {
                log.warn("워밍업 중 서킷 {} 이(가) {} → 실제 트래픽 전에 초기화", name, cb.getState());
                cb.reset();
            }
        }
        log.atInfo().addKeyValue("event", "warm_up").log("워밍업 완료: 추천 {}회 + 연관 {}회 ({} ms), 유저 단위 첫 반복 {} ms → 마지막 {} ms",
                recCalls, simCalls, (System.nanoTime() - t0) / 1_000_000, first, last);
    }
}

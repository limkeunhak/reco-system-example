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
 * 단계별 상세 설명은 {@link #recommend(long, String, Integer)} 의 주석(①~⑨)에 있다.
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

    /**
     * 유저 한 명, 슬롯 한 곳의 추천 목록을 만든다. {@code GET /v1/recommendations} 의 본체.
     *
     * <h3>전체 흐름</h3>
     * <pre>
     *  ① 준비     설정 스냅샷 1회 읽기 → 슬롯 확인 → 개수 결정 → 알고리즘 결정 → 모델 스냅샷
     *  ② 조기 종료 슬롯 꺼짐(SLOT_DISABLED) / 활성 모델 없음(NO_ACTIVE_MODEL) → 빈 목록
     *  ③ 후보     popularity 면 메모리의 인기 목록, 아니면 L1 Caffeine → L2 Redis → DB(서킷브레이커)
     *  ④ 재랭킹   model-server 에 최근 행동과 함께 보내 순서만 바꾼다 (100ms, 실패하면 배치 순서 그대로)
     *  ⑤ 운영 정책 캠페인 계획(plan) → BOOST 로 순서 조정
     *  ⑥ 제외 목록 보유 상품 + BLOCK + 오늘 노출 횟수 초과
     *  ⑦ 후처리   필터 → 다양성(카테고리 상한) → 부족하면 인기 상품으로 보충
     *  ⑧ PIN      캠페인 고정 노출을 지정 위치에 끼워 넣기
     *  ⑨ 마무리   fallback 사유 확정 → 응답 조립 → 메트릭·서빙 로그
     * </pre>
     *
     * <h3>읽을 때 기억할 세 가지</h3>
     * <ul>
     *   <li><b>요청 중에 외부를 거의 안 부른다.</b> 설정·모델·카탈로그는 백그라운드가 몇 초마다 갱신해 둔 메모리 스냅샷이다.
     *       요청이 네트워크를 타는 곳은 후보 캐시 미스(Redis/DB), model-server, 보유 상품·프로필 캐시 미스, 노출 횟수(Redis) 정도다.</li>
     *   <li><b>어떤 의존성이 죽어도 예외로 끝내지 않는다.</b> 실패는 {@link FallbackReason} 또는 rerank.reason 으로 바뀌어 응답에 실리고,
     *       메트릭으로 센다. 예외가 밖으로 나가는 건 잘못된 요청(UNKNOWN_SLOT, 400) 뿐이다.</li>
     *   <li><b>fallback 판정은 실험 해석과 직결된다.</b> "의도된 인기도"(control 그룹, 인기도 슬롯)는 fallback 이 아니고,
     *       개인화를 원했는데 인기 상품이 섞였을 때만 fallback 이다. 이게 틀리면 장애 지표와 A/B 비교가 둘 다 오염된다.</li>
     * </ul>
     *
     * <h3>이 메서드의 목적</h3>
     * 게임 상점 화면의 한 영역(지면)에 "이 유저에게 지금 보여 줄 상품 N개" 를 정해 준다. 단순히 모델 결과를 꺼내 주는 게 아니라
     * 세 가지를 한 번에 맞춘다: <b>개인화</b>(배치 모델 + 실시간 행동), <b>운영 의도</b>(캠페인 고정·부스트·제외),
     * <b>판매 규칙</b>(판매중지·이미 보유·지면 카테고리). 그리고 결과가 나중에 성과 분석으로 이어지도록 추적 정보를 붙여 돌려준다.
     *
     * <h3>입력값이 왜 필요한가</h3>
     * <ul>
     *   <li><b>userId</b>: 개인화의 열쇠. 배치가 미리 계산한 후보(rec_user_candidate), 보유 상품, 최근 행동(Redis), 레벨·결제 등급(캠페인 대상),
     *       A/B 그룹(해시)이 전부 userId 로 찾아진다. 같은 userId 는 언제 어느 서버로 와도 같은 실험 그룹이 나온다.</li>
     *   <li><b>slotId</b> (지면): 상점 화면에는 추천 영역이 여러 곳 있고, 영역마다 목적이 다르다.
     *       <ul>
     *         <li>shop_main(상점 메인): A/B 실험으로 알고리즘을 고르고, 재랭킹 켬, 10개</li>
     *         <li>after_purchase(결제 직후): item_cf 고정 + "하루 3번 이상 본 상품 제외" 빈도 제한, 6개</li>
     *         <li>event_tab(이벤트 탭): 패키지·코스튬만, 인기도, 재랭킹 끔</li>
     *         <li>consumable_shop(소모품 상점): 소모품·강화 재료 카테고리만</li>
     *       </ul>
     *       즉 slotId 하나로 <i>어떤 알고리즘을 · 몇 개 · 어떤 카테고리에서 · 재랭킹을 할지 · 어떤 캠페인을 적용할지 · 켜져 있는지</i>가 정해진다.
     *       이 정책은 코드가 아니라 운영 콘솔(rec_slot 테이블)에 있어서, 배포 없이 운영자가 바꾼다.
     *       또 응답·이벤트·메트릭에 slot 이 실려서 "메인 화면 추천과 결제 직후 추천 중 어느 쪽이 잘 팔리나" 를 지면별로 비교할 수 있다.
     *       기본값이 shop_main 인 이유: 지면을 모르는 단순 호출도 동작하게 하기 위해서다 (컨트롤러의 defaultValue).</li>
     *   <li><b>sizeParam</b>: 화면 레이아웃마다 카드 수가 달라서 호출자가 정할 수 있게 열어 뒀다. 안 주면 지면 기본값(rec_slot.default_size).
     *       상한은 컨트롤러가 막는다(recsys.max-size=50). 후보는 배치가 유저별 Top-50(pipeline train.top-n)까지만 만들어 두기 때문이다.</li>
     * </ul>
     *
     * @param userId    추천 대상 유저
     * @param slotId    지면 (shop_main, after_purchase, event_tab, consumable_shop …). 운영 콘솔이 관리한다
     * @param sizeParam 돌려줄 개수. null 이면 슬롯 기본 개수
     * @throws ApiException UNKNOWN_SLOT (400). 그 밖의 장애는 예외가 아니라 응답의 fallback 정보로 표현한다
     */
    public RecommendationResponse recommend(long userId, String slotId, Integer sizeParam) {
        // ─────────────────────────────────────────────────────────────────────────────
        // ① 준비
        //    목적: 이 요청이 따를 규칙(지면 정책, 알고리즘, 모델 버전)을 처음에 한 번 정해 두고 끝까지 바꾸지 않는다.
        //    왜: 설정·모델은 백그라운드가 몇 초마다 교체한다. 요청 도중에 다시 읽으면 앞뒤 단계가 서로 다른 설정을 볼 수 있다.
        // ─────────────────────────────────────────────────────────────────────────────
        long t0 = System.nanoTime();                    // 지연 측정 시작. finish() 에서 메트릭으로 기록
        String requestId = RequestIdFilter.current();   // 필터가 MDC 에 넣어 둔 값. 응답 → 클라이언트 이벤트 → 웨어하우스까지 이어지는 연결 키

        // 설정 스냅샷은 요청당 한 번만 읽고, 검증과 사용을 같은 스냅샷으로 한다 (4단계 리뷰 #8).
        // 예전엔 컨트롤러가 config.current() 로 슬롯을 확인하고 여기서 다시 읽어서, 그 사이 설정이 바뀌면 slot == null → NPE(500) 였다.
        // cfg 안에 슬롯 정책, 진행 중 캠페인, 실험 배정기(assigner), 설정 버전(ETag)이 함께 들어 있다.
        ServingConfigHolder.Effective cfg = config.current();
        ServingConfig.Slot slot = cfg.slot(slotId);
        if (slot == null) {
            // 유일하게 예외로 끝나는 경로: 호출자의 실수(없는 지면)라서 fallback 으로 감추면 연동 버그를 못 찾는다
            throw ApiException.badRequest("UNKNOWN_SLOT", "알 수 없는 slot: " + slotId + " (가능: " + new java.util.TreeSet<>(cfg.slots().keySet()) + ")");
        }
        int size = sizeParam != null ? sizeParam : slot.defaultSize();

        // 알고리즘 결정. 슬롯 전략이 EXPERIMENT 면 MD5(salt:userId) 버킷으로 control(popularity) / treatment(item_cf) 배정,
        // 아니면 슬롯에 고정된 알고리즘(예: after_purchase = item_cf)을 쓰고 그룹을 "slot_strategy" 로 기록해 A/B 집계에서 빠지게 한다.
        Assignment a = resolveAlgorithm(cfg, slot, userId);

        // 지금 서빙 중인 모델 버전 + 그 버전의 인기 목록(메모리). ActiveModelHolder 가 5초마다 DB 포인터를 보고 교체한다.
        // 요청 중간에 버전이 바뀌어도 이 요청은 끝까지 snap 하나만 쓴다 → 한 응답 안에 두 버전이 섞이지 않는다.
        ModelSnapshot snap = holder.current().orElse(null);

        // ─────────────────────────────────────────────────────────────────────────────
        // ② 조기 종료: 추천을 만들 수 없거나 만들면 안 되는 경우
        //    목적: 비싼 단계(후보 조회, model-server 호출)를 아예 타지 않고 빠르게 "빈 목록 + 사유" 로 끝낸다.
        //    왜 예외가 아니라 정상 응답(200)인가: 둘 다 운영상 정상적인 상태다. 호출자는 사유(fallbackReason)를 보고 화면을 정한다.
        // ─────────────────────────────────────────────────────────────────────────────
        if (!slot.enabled()) {
            // 운영자가 끈 지면. 인기 상품으로 채우지 않고 빈 목록을 준다 → 게임 클라이언트가 영역을 숨긴다.
            // sample-shop 도 이 사유는 2차 fallback(기본 진열)으로 채우지 않는다 (4단계 리뷰 #6)
            return finish(t0, empty(requestId, userId, slotId, snap, a, FallbackReason.SLOT_DISABLED, cfg), 0);
        }
        if (snap == null) {
            // 파이프라인을 한 번도 publish 하지 않은 상태. 인기 목록조차 없으므로 빈 목록.
            // 이 상태에서는 ModelHealthIndicator 가 readiness 를 막아 애초에 트래픽이 거의 오지 않는다
            return finish(t0, empty(requestId, userId, slotId, null, a, FallbackReason.NO_ACTIVE_MODEL, cfg), 0);
        }

        // ─────────────────────────────────────────────────────────────────────────────
        // ③ 후보 조회: 배치가 미리 계산해 둔 "이 유저가 좋아할 만한 상품" 목록 (점수 내림차순)
        //    목적: 추천의 재료를 가져온다. 이후 단계는 전부 이 목록을 거르고 다시 정렬할 뿐, 새 상품을 만들어 내지 않는다.
        //    왜 미리 계산하나: 300개 상품 × 수천 명 유저의 점수를 요청마다 계산하면 수십 ms 안에 끝낼 수 없다.
        //        배치가 밤에 유저별 Top-50 을 rec_user_candidate 에 넣어 두고, 서빙은 꺼내기만 한다 (이 구조의 핵심).
        //    왜 캐시를 두 겹 두나: 같은 유저가 상점을 여러 번 열어도 DB 는 한 번만 치게. 후보는 하루 동안 안 바뀌는 읽기 전용 데이터라 캐시 효율이 높다.
        // ─────────────────────────────────────────────────────────────────────────────
        FallbackReason reason = null;   // null = 정상. 아래에서 실패 원인이 생기면 채운다
        List<ScoredItem> candidates;
        if (POPULARITY.equals(a.algorithm())) {
            candidates = snap.popular(); // 인기도가 "의도된" 알고리즘이면 fallback 아님
        } else {
            // 캐시 키에 모델 버전이 들어간다 → 버전이 바뀌면 키 자체가 달라져서 옛 캐시를 지우지 않아도 새 후보를 읽는다
            String key = snap.version() + ":" + a.algorithm() + ":" + userId;
            try {
                // 3단 조회. Caffeine 의 get(key, loader) 는 같은 키에 동시 요청이 몰려도 loader 를 한 번만 실행한다 (캐시 스탬피드 방지)
                //   L1 Caffeine(이 JVM 메모리, µs) → 없으면 L2 Redis(서버 간 공유, ~1ms) → 없으면 DB (서킷브레이커로 감쌈)
                //   DB 에서 읽은 값은 Redis 에 채워 두고, 반환값은 Caffeine 이 자동으로 저장한다
                // 빈 목록도 캐시된다: cold-start 유저가 상점을 열 때마다 DB 를 치지 않게 (TTL 10분 뒤 다시 확인)
                candidates = caches.candidates().get(key, k -> realtime.getCachedCandidates(k).orElseGet(() -> {
                    List<ScoredItem> fromDb = protect(() -> repository.findCandidates(snap.version(), a.algorithm(), userId));
                    realtime.putCachedCandidates(k, fromDb);
                    return fromDb;
                }));
                if (candidates.isEmpty()) reason = FallbackReason.NO_CANDIDATES; // cold-start 유저
            } catch (CallNotPermittedException e) {
                // 서킷 OPEN: 최근 DB 호출이 연달아 실패/지연돼서 DB 를 아예 부르지 않고 바로 포기한 경우 (DB 를 쉬게 해 준다)
                reason = FallbackReason.CIRCUIT_OPEN;
                candidates = List.of();
            } catch (Exception e) {
                // DB 오류·쿼리 타임아웃(1초). 이 실패도 서킷브레이커 통계에 쌓여 반복되면 위의 CIRCUIT_OPEN 으로 넘어간다
                log.warn("후보 조회 실패 userId={} : {}", userId, e.toString());
                reason = FallbackReason.DB_ERROR;
                candidates = List.of();
            }
            // 여기서 후보가 비어도 끝내지 않는다. ⑦ 후처리가 snap.popular()(메모리의 인기 목록)로 채워서 응답은 나간다.
            // DB 가 죽어도 화면이 비지 않는 이유가 이것이다 (인기 목록은 DB 가 아니라 모델 스냅샷에 들어 있다)
        }

        // ─────────────────────────────────────────────────────────────────────────────
        // ④ 실시간 재랭킹: 배치가 모르는 "방금 본·산 상품" 을 반영해 순서만 바꾼다 (후보를 새로 만들지는 않는다)
        //    목적: 어젯밤 계산한 후보에 "오늘 이 유저가 방금 한 행동" 을 섞는다. 무기를 방금 클릭했다면 강화 재료를 앞으로.
        //    왜 별도 서버(Python)인가: 모델 벡터를 다루는 코드는 학습 코드와 같은 언어·라이브러리로 두는 게 자연스럽다.
        //    왜 100ms 상한인가: 재랭킹은 "있으면 좋은" 단계다. 이것 때문에 게임 서버 타임아웃(300ms)을 넘기면 화면 전체를 잃는다.
        // ─────────────────────────────────────────────────────────────────────────────
        // 실험 대조군(popularity)은 재랭킹하지 않는다: 대조군에 개인화가 섞이면 실험 비교가 무의미해진다
        // rr.reason 은 응답의 rerank.reason 으로 나간다. 재랭킹을 안 한 이유를 "의도(DISABLED, CONTROL_GROUP)" 와
        // "장애(TIMEOUT, ERROR, CIRCUIT_OPEN, NO_MODEL)" 로 구분해야 model-server 장애율을 정확히 셀 수 있다
        List<Long> recent = List.of();
        ModelServerClient.RerankResult rr;
        if (!slot.rerankEnabled()) {
            rr = new ModelServerClient.RerankResult(candidates, false, "DISABLED", null);
        } else if (POPULARITY.equals(a.algorithm())) {
            rr = new ModelServerClient.RerankResult(candidates, false, "CONTROL_GROUP", null);
        } else {
            // 최근 행동 = 최근 클릭·구매한 상품 id (Redis LIST recent:{userId}, 이벤트 수집 때 쌓인다). Redis 가 죽으면 빈 목록 (fail-open)
            recent = realtime.recentItems(userId, recentSize);
            // model-server 가 BPR 벡터로 "최근 행동과 가까운 후보" 를 앞으로 당긴다. 100ms 를 넘거나 실패하면
            // 받은 후보를 그대로 돌려준다 (applied=false). snap.version() 을 함께 보내 같은 버전 벡터로 계산하게 한다
            rr = modelServer.rerank(userId, snap.version(), candidates, recent);
        }
        candidates = rr.items();   // 재랭킹이 됐든 안 됐든 이후 단계는 이 순서를 기준으로 한다

        // ─────────────────────────────────────────────────────────────────────────────
        // ⑤ 운영 정책 1: 캠페인 계획 + BOOST
        //    목적: 모델이 모르는 게임팀의 사정(이벤트 기간에 밀 상품, 판매 종료 예정 상품)을 추천에 반영한다.
        //    왜 모델이 아니라 규칙인가: "이번 주말 크리스마스 패키지를 밀자" 는 과거 데이터에 없다. 운영자가 콘솔에서 바로 켜고 끌 수 있어야 한다.
        // ─────────────────────────────────────────────────────────────────────────────
        // 프로필(레벨, 결제 등급)은 "대상 조건이 있는 캠페인" 판정에만 쓴다. 조회 실패면 null → 조건 있는 캠페인은 적용하지 않는다
        UserProfile profile = profile(userId);
        // plan = 지금 시각·이 슬롯·이 유저에 해당하는 캠페인들을 우선순위 순으로 모아 "제외 목록 / 부스트 배수 / 고정 위치" 로 정리한 것.
        // 순수 함수라 CampaignRulesTest 에서 경우별로 확인할 수 있다
        CampaignRules.Plan plan = CampaignRules.plan(cfg.campaigns(), slotId, profile, LocalDateTime.now());
        // BOOST: 점수 = (1/순위) × 배수 로 다시 매기고 재정렬. 원시 점수에 곱하지 않는 이유는 applyBoosts 주석 참고 (음수 점수, 과한 증폭).
        // 필터보다 먼저 하는 이유: 부스트는 "후보 안에서의 순서" 를 바꾸는 것이고, 다양성 단계가 이 순서대로 고르기 때문이다
        candidates = CampaignRules.applyBoosts(candidates, plan);

        // ─────────────────────────────────────────────────────────────────────────────
        // ⑥ 제외할 상품 모으기
        //    목적: "보여 주면 안 되는 상품" 과 "보여 주면 짜증 나는 상품" 을 모은다.
        //    왜: 이미 산 1회성 코스튬을 또 추천하면 클릭도 안 되고 신뢰만 떨어진다. 같은 상품을 하루 종일 보여 주면 피로도가 쌓인다.
        // ─────────────────────────────────────────────────────────────────────────────
        // 보유 상품: 조회 실패 시 필터 없이 진행 (fail-open). 막아버리면(fail-close) 추천 전체가 죽는다.
        // 단, 조용히 넘기지 않는다 (1단계 리뷰 #8): 이 동안 이미 산 1회성 상품이 다시 노출될 수 있으므로 로그 + 메트릭으로 감지한다.
        // 캐시 TTL 은 30초로 짧고, 구매 이벤트가 오면 EventService 가 이 유저 항목을 바로 지운다 → "방금 산 코스튬" 이 바로 빠진다
        Set<Long> owned;
        try {
            owned = caches.owned().get(userId, k -> protect(() -> repository.findOwnedItems(userId)));
        } catch (Exception e) {
            metrics.failOpen("owned_items", e);
            log.warn("보유 상품 조회 실패 → 보유 필터 없이 진행 (fail-open) userId={} : {}", userId, e.toString());
            owned = Set.of();
        }
        // 제외 목록 = 캠페인 BLOCK + (슬롯에 빈도 제한이 있으면) 오늘 이미 N번 노출된 상품.
        // 판매중지·보유·허용 카테고리는 여기가 아니라 ⑦ 후처리가 카탈로그를 보고 거른다
        Set<Long> exclude = new HashSet<>(plan.blocked());
        if (slot.frequencyCap() > 0) {
            // 노출 빈도 제한: 오늘 이미 N번 보여준 상품은 뺀다 ("또 이거야?" 피로도 방지). 횟수는 서버 간 공유(Redis)
            // 횟수는 노출 이벤트(POST /v1/events)가 올릴 때 쌓인다. 응답을 줬다는 것만으로는 세지 않는다 (실제로 화면에 보였는지 모르므로)
            realtime.todayImpressions(userId).forEach((item, n) -> { if (n >= slot.frequencyCap()) exclude.add(item); });
        }

        // ─────────────────────────────────────────────────────────────────────────────
        // ⑦ 후처리: 필터 → 다양성 → 보충 (CandidatePostProcessor, 순수 함수)
        //    목적: 후보를 "실제로 화면에 내보낼 N개" 로 만든다. 팔 수 있는 것만, 한 카테고리에 몰리지 않게, 개수는 꼭 채워서.
        //    왜 순수 함수로 떼었나: 스프링·DB 없이 입력 목록만 넣어 단위 테스트할 수 있다 (CandidatePostProcessorTest). 추천 품질 규칙이 몰려 있는 곳이라 테스트가 중요하다.
        // ─────────────────────────────────────────────────────────────────────────────
        //   필터: 카탈로그에 없음 / 판매중지 / 이미 가진 1회성 상품 / 슬롯 허용 카테고리 밖 / 제외 목록
        //         후보는 하루 전에 만들어졌지만 판매 상태·보유 여부는 그 사이 바뀐다 → 서빙 시점에 최신 상태로 다시 거른다
        //   고르기 순서: 개인화(카테고리 상한 지킴) → 개인화(상한 해제) → 인기(상한 지킴) → 인기(상한 해제)
        //         개인화 후보를 다 쓴 뒤에도 모자랄 때만 인기 상품을 넣는다. 다양성을 이유로 인기 상품을 섞으면
        //         fallback 지표가 오염되고 treatment 그룹에 인기도 추천이 끼어든다 (1단계 리뷰 #2)
        //   ③에서 후보가 비었으면(cold-start, DB 장애) 여기서 전부 인기 목록으로 채워진다
        var result = CandidatePostProcessor.process(candidates, a.algorithm(), snap.popular(), POPULARITY,
                catalog.snapshot(), owned, exclude, slot.policy(), size);

        // ─────────────────────────────────────────────────────────────────────────────
        // ⑧ 운영 정책 2: PIN (고정 노출)
        //    목적: 운영자가 "이 상품은 2번째 칸에 반드시" 라고 정한 것을 보장한다 (예: 신규 유저 대상 스타터 패키지).
        // ─────────────────────────────────────────────────────────────────────────────
        // 다양성·필터가 끝난 "최종 목록" 의 지정 위치에 끼워 넣는다. 맨 마지막에 하는 이유: 앞에서 하면 다양성 재정렬이 위치를 흐트러뜨린다.
        // 고정 상품도 판매중지·보유·BLOCK·허용 카테고리 규칙은 지키고, 같은 상품이 목록에 이미 있으면 원래 자리에서 빼서 옮긴다.
        // 끼워 넣은 뒤 size 로 자르므로 맨 끝 상품(대개 보충된 인기 상품)이 밀려날 수 있다
        var items = CampaignRules.applyPins(result.items(), plan, catalog.snapshot(), owned, slot.policy(), size);

        // ─────────────────────────────────────────────────────────────────────────────
        // ⑨ 마무리: fallback 판정 → 응답 → 메트릭·로그
        //    목적: "무엇을 왜 보여 줬나" 를 남긴다. 추천은 보여 준 뒤 클릭·구매를 봐야 좋은지 나쁜지 알 수 있어서,
        //          응답에 실린 추적 정보가 다음 날 성과 분석과 재학습의 재료가 된다 (피드백 루프의 시작점).
        //    왜 fallback 사유를 따로 남기나: fallback 비율은 장애 감시 지표다. 사유가 섞이면 "DB 가 아픈지, 신규 유저가 늘었는지" 를 구분할 수 없다.
        // ─────────────────────────────────────────────────────────────────────────────
        // "인기도로 채웠다" 는 최종 목록 기준으로 판정한다 (4단계 리뷰 #10): PIN 이 보충된 인기 상품을 밀어냈으면 fallback 이 아니다.
        // reason 이 이미 있으면(NO_CANDIDATES, CIRCUIT_OPEN, DB_ERROR) 그 원인을 덮어쓰지 않는다 → 더 근본적인 원인이 남는다
        if (reason == null && !POPULARITY.equals(a.algorithm()) && items.stream().anyMatch(i -> POPULARITY.equals(i.source()))) {
            reason = FallbackReason.INSUFFICIENT_CANDIDATES;
        }
        // 응답에는 상품 목록 말고도 추적용 정보가 함께 나간다. 클라이언트는 노출·클릭 이벤트에 이 값들을 그대로 돌려보내야 한다:
        //   requestId, modelVersion, experiment(group/algorithm) → 어떤 모델·실험군의 추천이 클릭됐는지 귀속
        //   items[].source (item_cf / popularity / campaign_pin) → 추천 출처별 성과
        //   rerank, matchedCampaigns, configVersion → 장애 조사 때 "그 순간 어떤 설정·상태였나" 재현
        var res = new RecommendationResponse(requestId, userId, slotId, snap.version(), a, reason != null,
                reason == null ? null : reason.name(), items,
                new RecommendationResponse.Rerank(rr.applied(), rr.reason(), rr.modelVersion(), recent.size(), rr.versionMismatch()),
                plan.matchedCampaigns(), cfg.configVersion(), Instant.now());
        if (!result.filtered().isEmpty()) log.debug("필터 제외 {}", result.filtered());   // 사유별 제외 개수 (예: {not_on_sale=2, already_owned=1})
        // 마지막 인자 = 인기 목록에서 채운 개수. 서빙 로그에 남겨 "개인화가 얼마나 모자랐나" 를 볼 수 있게 한다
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

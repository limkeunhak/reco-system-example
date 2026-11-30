# 1단계 리뷰 결과 (Gemini 리뷰 → 메인 세션 검증)

Gemini(Antigravity)가 1단계 스냅샷을 리뷰했고, 메인 세션이 각 항목을 코드에서 직접 확인했다.
아래는 확인된 항목만 남기고 우선순위를 다시 매긴 것이다. 2단계 작업으로 코드가 바뀌었으면 현재 코드 기준으로 판단해서 고친다.

리뷰 시점 빌드: `./gradlew build` 성공, 테스트 29개 통과.

## 반드시 고칠 것

### 1. 모델 전환 시 상품 마스터(CatalogService)가 함께 갱신되지 않음 — 높음
- 위치: `recommend-api/.../model/ActiveModelHolder.java` `refresh()`, `service/CatalogService.java`, `ops/ModelHealthIndicator.java`
- 확인: `ActiveModelHolder.refresh()`는 인기 목록 로드와 캐시 무효화만 한다. 카탈로그는 기동 시 1회와 60초 주기로만 갱신된다.
- 시나리오: 빈 DB로 API를 먼저 띄우고 pipeline을 돌리면 5초 뒤 readiness는 UP이 되는데, 카탈로그는 최대 60초간 빈 맵이다.
  그동안 모든 후보가 unknown_item으로 걸러져 `items: []`, similar는 404, events는 400. 새 버전에 신상품이 있거나 판매 상태가 바뀐 경우도 같다.
- 수정: 버전 전환 시 카탈로그를 먼저 갱신하고 나서 포인터를 바꾼다. readiness는 카탈로그가 비어 있으면 DOWN.
  통합 테스트에 "새 상품이 포함된 버전으로 전환" 케이스를 추가한다(기존 핫스왑 테스트는 이미 있는 상품만 써서 이 버그를 못 잡았다).

### 2. 다양성 보충이 "후보 부족 fallback"으로 집계됨 — 중간
- 위치: `recommend-api/.../service/CandidatePostProcessor.java` `process()`, `RecommendationService.java`의 `INSUFFICIENT_CANDIDATES` 판정
- 확인: 카테고리 상한을 지킨 채 primary → **fallback(인기)** → 상한 해제 후 primary 순서로 채운다.
  개인화 후보가 충분해도 선호 카테고리가 2~3개에 몰려 있으면 인기 상품이 섞이고 `fallback=true, INSUFFICIENT_CANDIDATES`가 된다.
- 영향: 장애 감시용 fallback 비율 지표가 오염되고, A/B 실험군(item_cf)에 인기도 추천이 섞여 비교가 흐려진다.
- 수정: 정책을 정해서 명시한다. 권장: 상한 해제 후 primary까지 먼저 쓰고, 그래도 부족할 때만 인기 목록으로 채운다.
  다양성을 위해 인기 상품을 넣는 정책을 유지한다면 `DIVERSITY_FILL` 같은 별도 사유로 분리해 장애성 fallback과 구분한다.
  학습 문서에 이 트레이드오프를 설명한다.

### 3. 이벤트 시각 검증 없음 + 분할 기준이 MAX(ts) — 중간
- 위치: `recommend-api/.../web/dto/EventRequest.java`의 `ts`, `pipeline/src/main/resources/sql/transform_clean.sql`의 `feat.split_info`
- 확인: `ts`에 제약이 없고, 분할 기준이 `MAX(ts) - testDays`다. 미래 시각 이벤트 한 건이면 cutoff가 밀려 test 집합이 거의 빈다.
  합성 데이터의 end-date와 API로 들어온 현재 시각 이벤트가 섞일 때도 분할이 크게 흔들린다.
- 수정: `ts`는 서버 수신 시각 기준으로 미래 값을 거부(또는 서버 시각으로 대체). 분할 기준은 배치 기준 시각(as-of)을 명시적으로 쓰는 방식을 검토하고, 문서에 이유를 적는다.

### 4. 신규 유저 이벤트가 transform에서 조용히 사라짐 — 중간
- 위치: `transform_clean.sql`의 `JOIN raw.users`
- 확인: 유저 마스터에 없는 userId(예: demo의 999991, 샘플 상점의 신규 유저)의 이벤트는 API에서 202로 받고 ingest까지 되지만 stg.events에서 빠진다.
  cold start 유저가 행동을 해도 다음 학습에 반영되지 않는다.
- 수정: 정책을 정해 명시한다(LEFT JOIN으로 허용하고 유저 속성은 NULL 처리, 또는 유저 마스터 동기화를 전제로 하고 제거 건수를 로그·지표로 남김).
  학습자에게 "신규 유저가 행동하면 다음 배치에서 개인화된다"는 흐름이 보이는 쪽을 권장.

## 고치면 좋은 것

5. **BPR 음성 샘플링 무한 루프 가능성** — `pipeline/.../model/BprMfModel.java` 음성 샘플링 `do-while`.
   모든 상품과 상호작용한 유저가 있으면 끝나지 않는다. 그런 유저는 건너뛴다.
6. **평가 경로에 분할 시점 이후 출시 상품 포함** — `TrainingDataLoader.load("")`, `EvaluateStage`의 onSale 조회가 `stg.items` 전체를 쓴다.
   eval용 학습·평가에서는 `released_at <= cutoff` 상품만 쓰고, LEARNING.md에 "마스터 테이블의 시점 누수(SCD)"를 짧게 설명한다.
7. **publish 실패 시 STAGED 고아 데이터 / rollback 비원자적** — `ServingModelRegistry.rollback()`이 확인과 전환을 다른 트랜잭션에서 한다.
   `PublishStage`가 적재 도중 실패하면 STAGED 버전과 행이 남고 cleanup이 안 지운다. evaluate 없이 publish하면 안내 메시지 대신 SQL 예외.
   rollback은 한 트랜잭션 + 잠금으로, publish 실패 시 FAILED 처리 후 정리, eval_result 확인은 STAGED 등록 전에.
8. **보유 상품 조회 실패를 조용히 삼킴** — `RecommendationService`의 owned fail-open, `SimilarItemService`의 DB_ERROR 분기.
   fail-open 자체는 맞지만 `log.warn` + 전용 메트릭을 남긴다(이미 산 1회성 상품이 다시 노출되는 상황을 감지해야 함).
9. **경계값** — `RankingMetrics.ndcgAtK`에 `k <= 0` 방어(현재 NaN), `ItemCfModel`에서 score ≤ 0 엔트리 무시.
10. **pipeline 핵심 단계 테스트 부재** — transform 누수 방지(test 기간 이벤트가 피처에 안 섞이는지), publish 게이트 통과/실패,
    전환·롤백·정리 테스트를 인메모리 DuckDB + H2로 추가.

## 문서 정정
- `docs/LEARNING.md` 상단의 "9장의 표" → 실제 10장. 랭킹 모델 관련 과제 번호 #6 → #8.
- `docs/LEARNING.md`에서 experimentGroup·modelVersion이 웨어하우스까지 들어가는 것처럼 읽히는 부분: 현재는 ingest에서 빠져 있다(과제 #5).
  샘플 상점이 A/B 분석에 이 값들을 쓰므로, 과제로 남기기보다 **ingest에 포함시키는 쪽을 권장**.
- `RecommendationController`의 `@Max(50)` 하드코딩, `similar()`에 `recsys.max-size` 미적용 → 설정값으로 통일.

## 참고(선택)
- `transform_features.sql`의 인기도 감쇠 상수 7.0을 설정으로, 쓰이지 않는 `ctr_smoothed`는 용도 주석.

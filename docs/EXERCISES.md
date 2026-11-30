# 실습 과제

쉬운 것부터 순서대로 배치했습니다. 각 과제에 **목표 / 힌트(어느 파일을 볼지) / 확인 방법**을 적었습니다.
과제를 시작하기 전에 `./gradlew build`와 `./gradlew :pipeline:bootRun --args='all'`이 통과하는지 확인하세요.

---

## 1. 하이퍼파라미터 바꿔서 평가 비교하기 (워밍업)

**목표**: 설정 하나가 지표를 얼마나 바꾸는지 체감하기.

다음 설정을 바꿔 가며 `train evaluate`를 반복하고 NDCG@10을 표로 정리합니다.

```bash
./gradlew :pipeline:bootRun --args='transform train evaluate --pipeline.transform.purchase-weight=1.0'
./gradlew :pipeline:bootRun --args='train evaluate --pipeline.train.cf-shrinkage=0'
./gradlew :pipeline:bootRun --args='train evaluate --pipeline.train.mf.factors=8 --pipeline.train.mf.epochs=5'
./gradlew :pipeline:bootRun --args='transform train evaluate --pipeline.transform.decay-days=3'
```

- 생각해 볼 것: 구매 가중치를 1로 낮추면 왜 결과가 달라질까요? shrinkage 0이면 연관 상품(`model.item_similarity_eval`)이 어떻게 바뀌나요?
- 확인: `data/reports/evaluation.md`

---

## 2. 새 비즈니스 필터 추가: "최근 3일 내 노출 5회 이상인데 클릭하지 않은 상품 제외"

**목표**: 서빙 필터를 추가하고 테스트로 보호하기. 피로도(fatigue) 필터라고 부르는 실무에서 흔한 규칙입니다.

- 힌트
  - 노출 정보는 서빙 DB에 없습니다. 두 가지 방법이 있습니다.
    (a) 배치에서 `feat` 테이블로 계산해 `publish`가 새 테이블(`user_fatigued_item`)에 적재하는 방법
    (b) `POST /v1/events`의 impression을 메모리 카운터(Caffeine)로 세는 방법. 각각의 장단점(정확성, 서버 여러 대일 때)을 비교해 보세요.
  - `CandidatePostProcessor.filter`에 사유 `"fatigued"`를 추가하고, `exclude` 집합으로 넘기면 코드가 가장 적게 바뀝니다.
  - `db/serving-schema.sql`, `ServingRepository`, `RecommendationService.recommend`
- 확인: `CandidatePostProcessorTest`에 케이스를 추가하고, 통합 테스트에서 impression 5회를 보낸 뒤 해당 상품이 빠지는지 확인합니다.

---

## 3. 새 모델 추가 후 평가 비교: "카테고리 인기도" 모델

**목표**: 모델 하나를 처음부터 끝까지(학습 → 평가 → 배포 → 서빙) 붙여 보기.

유저가 가장 많이 반응한 카테고리 2개에서 인기 상품을 뽑는 간단한 개인화 모델입니다.

- 힌트
  1. `pipeline/.../model/CategoryPopularityModel.java` 작성 (`TrainingData`의 `interactions`와 `items`, `popularity` 사용)
  2. `TrainStage.trainAndSave`의 후보 루프에 `append(app, "cat_pop", ...)` 추가
  3. `EvaluateStage.MODELS`에 `"cat_pop"` 추가
  4. 서빙에서 쓰려면 `application.yml`의 `recsys.experiment.groups`에 그룹을 추가합니다 (예: 0–32 / 33–65 / 66–99)
- 확인: 평가 표에서 popularity와 item_cf 사이 어디쯤 나오나요? Coverage는요?

---

## 4. Cold-start 개선: 신규 유저에게 "결제 등급별 인기 상품"

**목표**: 이력이 없는 유저를 위해 속성(콘텐츠) 기반 fallback 만들기.

- 이미 있는 것 (먼저 읽어 보기): `user_profile`(레벨·결제 등급)은 2단계부터 publish가 서빙 DB에 적재하고(`PublishStage`), recommend-api가 캐시해서 캠페인 대상 조건에 씁니다(`RecommendationService.profile`, `CampaignRules.targets`). 이 과제는 그 데이터를 **추천 fallback**에도 쓰는 확장입니다.
- 힌트
  - `raw.users`에 `pay_tier`와 `level`이 있습니다. `transform_features.sql`에 `feat.item_popularity_by_tier`(tier, item_id, score)를 추가합니다.
  - 서빙 DB에 `rec_popular_item_by_segment(model_version, segment, rank_no, item_id, score)`를 추가하고, `publish`에서 적재합니다.
  - `RecommendationService`에서 `NO_CANDIDATES`일 때 이미 읽어 둔 `UserProfile`의 등급으로 세그먼트 인기 목록을 fallback으로 씁니다.
  - 3단계부터 유저 마스터에 없는 신규 유저도 이벤트가 남습니다(`is_new_user`). 프로필이 없는 이 유저들은 어떻게 처리할지 정하세요.
- 확인: `EvaluateStage`의 `cold` 세그먼트 점수가 전체 인기도보다 오르는지 봅니다. 평가 코드에도 같은 fallback을 넣어야 공정합니다.

---

## 5. A/B 테스트 결과 집계 SQL 쓰기

**목표**: 온라인 실험 결과를 웨어하우스에서 분석하기.

1. API를 켜고, 아래처럼 노출/클릭/구매 이벤트를 보내는 스크립트를 만듭니다. 응답의 `experiment.group`, `modelVersion`, `requestId`를 그대로 넣어야 합니다.
   - 각 유저의 추천 결과 10개를 impression으로 보내고, 그중 일부를 click으로 보냅니다.
   - 합성 데이터의 숨은 선호를 흉내 내려면 `data/raw/users`를 참고해도 좋습니다.
2. 3단계부터 `stg.events`에 `request_id`, `experiment_group`, `model_version`, `position`, `rec_source`가 들어 있습니다 (`ingest_api_events.sql`). sample-shop 시뮬레이터를 돌리면 쉽게 쌓을 수 있습니다.
3. 그룹별 CTR(click/impression)과 구매 전환율을 구하는 SQL을 `pipeline/src/main/resources/sql/ab_report.sql`로 작성합니다. 노출과 클릭을 `request_id + item_id`로 조인하세요. sample-shop의 A/B 화면 숫자와 같은지 비교해 보세요.
4. 위치(`position`)별 CTR을 구해 위치 편향을 확인합니다. `rec_source='campaign_pin'` 카드와 알고리즘 카드의 CTR도 따로 봅니다.
- 생각해 볼 것: 두 그룹 유저 수가 50:50에서 크게 벗어나면 (SRM) 무엇을 의심해야 할까요? 차이가 통계적으로 유의한지는 어떻게 판단할까요?

---

## 6. 장애 상황 재현하고 관찰하기

**목표**: 서킷브레이커, 타임아웃, fallback이 실제로 어떻게 움직이는지 눈으로 보기.

```bash
# 터미널 1: API 실행
./gradlew :recommend-api:bootRun
# 터미널 2: 관찰
watch -n1 'curl -s localhost:8080/admin/stats'
# 터미널 3: 장애 주입과 트래픽
curl -X POST "localhost:8080/admin/chaos?failureRate=0.6"
for u in $(seq 1 100); do curl -s "localhost:8080/v1/recommendations?userId=$u" | grep -o '"fallbackReason":"[A-Z_]*"'; done | sort | uniq -c
curl -X POST "localhost:8080/admin/chaos?failureRate=0&latencyMs=400"     # 느린 DB
curl -X POST "localhost:8080/admin/chaos?latencyMs=1500"                  # 매우 느린 DB
```

- 관찰할 것
  - 서킷이 OPEN이 되는 시점과 10초 뒤 HALF_OPEN → CLOSED로 돌아오는 과정 (`/actuator/circuitbreakers`)
  - `latencyMs=1500`일 때 캐시에 없는 유저의 응답 시간은 1.5초 이상입니다 (후보 조회와 보유 상품 조회가 각각 지연되므로 최대 약 3초). 쿼리 타임아웃(1초)이 왜 이걸 막지 못할까요? (힌트: 지연이 JDBC 바깥 `Thread.sleep`에서 일어남)
    → 실제로 막으려면 Resilience4j **TimeLimiter**나 **Bulkhead**가 필요합니다. 하나 적용해 보세요.
  - 캐시에 이미 있는 유저는 장애 중에도 개인화 추천이 나옵니다. 왜 그럴까요?
- 추가 과제: 서빙 DB 파일을 지우거나 이름을 바꿔 "진짜" DB 장애를 내 보세요. 모델 버전 폴링은 어떻게 반응하나요?

---

## 7. 배포 사고 재현: 망가진 모델이 배포되려 할 때

**목표**: 배포 게이트가 어떤 사고를 막는지 이해하고, 게이트를 하나 추가하기.

1. 품질 게이트 실패 재현: `--args='publish --pipeline.publish.min-ndcg=0.9'` → 종료 코드 3, `/admin/model`에 FAILED로 남고 서빙 버전은 그대로입니다.
2. "데이터가 비는" 사고 재현: `TrainStage`에서 bpr_mf 후보를 일부러 비우거나 `pipeline.train.top-n=0`으로 실행해 보세요. 어떤 검증이 잡아내나요? 못 잡는다면 어떤 검증을 추가해야 할까요?
3. 새 게이트 추가: **이전 활성 버전 대비 지표가 20% 이상 떨어지면 배포 거부**. 이전 버전의 지표는 `model_version.metrics_json`에 있습니다.
4. 롤백 연습: 배포 후 `--args='rollback'` → API 로그에서 전환을 확인합니다. 롤백을 두 번 하면 어떻게 되나요?

---

## 8. (도전) 실시간 피처 한 개 넣기: 세션 내 최근 클릭 카테고리 부스팅

> 2단계에서 비슷한 기능(Redis 최근 행동 → model-server 재랭킹)이 들어갔습니다. 이 과제는 model-server 없이 recommend-api 안에서 직접 해 보는 버전입니다. 두 방식의 장단점(지연, 배포, 언어)을 비교해 보세요.

**목표**: 배치 추천에 실시간 신호를 섞는 하이브리드 구조 체험하기.

- 유저가 최근 10분 안에 클릭한 상품의 카테고리를 API 메모리(Caffeine, TTL 10분)에 기록합니다 (`EventService`).
- `RecommendationService`에서 후보 점수에 그 카테고리면 ×1.5를 곱한 뒤 재정렬합니다.
- 생각해 볼 것: 서버가 여러 대면 이 상태를 어디에 둬야 할까요? (Redis) 이 효과를 오프라인으로 평가할 수 있을까요? (세션 단위 리플레이)
- 확인: 클릭 이벤트를 보내기 전과 후의 추천 순서를 비교하는 통합 테스트를 작성합니다.

---

# 2단계 실습 (운영 콘솔, 모델 서버, Redis, Airflow)

준비: 파이프라인 `all` → model-server → admin-console → recommend-api를 순서대로 띄웁니다 (README 3장).

## 9. 새 캠페인 정책 유형 추가: "카테고리 부스트"

**목표**: 운영 콘솔(Kotlin)부터 서빙(Java)까지 계약을 하나 늘려 보기.

"이벤트 기간 동안 PET 카테고리 전체를 1.3배"처럼 상품 단위가 아니라 카테고리 단위로 부스트하는 정책을 만듭니다.

- 힌트
  1. `db/admin-schema.sql`: `campaign_item`에 `category` 컬럼을 추가하거나 별도 테이블(`campaign_category_boost`)을 만듭니다. 기존 DB에는 `CREATE TABLE IF NOT EXISTS`가 컬럼을 추가해 주지 않으니 `rm -rf data`가 필요합니다. 실무라면 Flyway 마이그레이션을 씁니다.
  2. `admin-console/.../campaign/CampaignEntities.kt`, `CampaignRules.kt`(검증: 알 수 없는 카테고리, 배수 범위), `CampaignApi.kt`(DTO)
  3. `internal/ServingConfig.kt`의 `CampaignItemConfig` ↔ `recommend-api/.../config/ServingConfig.java`의 `CampaignItem` (**양쪽 계약을 같이** 바꿔야 합니다)
  4. `recommend-api/.../service/CampaignRules.java`의 `plan` / `applyBoosts`
- 확인: `CampaignRulesTest`와 `RulesTest`에 케이스를 추가하고, curl로 캠페인을 만든 뒤 PET이 위로 올라오는지 봅니다.
- 생각해 볼 것: 계약 필드를 추가할 때 recommend-api를 먼저 배포해야 할까요, admin-console을 먼저 배포해야 할까요? (알 수 없는 필드를 무시하는 쪽이 먼저)

## 10. 모델 서버 장애 재현하고 Grafana/메트릭으로 관찰하기

**목표**: "모델 서버가 죽어도 추천은 나간다"를 숫자로 확인하기.

```bash
# 부하 (터미널 A)
while true; do curl -s "localhost:8080/v1/recommendations?userId=$((RANDOM % 2000 + 1))" > /dev/null; done
# 관찰 (터미널 B)
watch -n1 "curl -s localhost:8080/actuator/prometheus | grep -E '^recsys_model_server_calls_total'"
# 장애 주입 (터미널 C)
curl -X POST localhost:8090/admin/chaos -H 'Content-Type: application/json' -d '{"latencyMs":150}'   # 타임아웃(100ms) 초과
curl -X POST localhost:8090/admin/chaos -H 'Content-Type: application/json' -d '{"failureRate":0.5}' # 절반 실패
# model-server 프로세스 종료(Ctrl+C) → UNAVAILABLE → CIRCUIT_OPEN, 다시 켜면 5초 뒤 HALF_OPEN → CLOSED
```
- 관찰할 것: outcome별 카운터 변화, `rerank.reason` 변화, 추천 p99 지연 (타임아웃이 지연에 어떻게 더해지나?)
- 추가 과제: 타임아웃을 30ms로 줄이면 어떻게 되나요? 모델 서버의 p95(`model_server_rerank_latency_seconds`)를 보고 적정 타임아웃을 정하는 기준을 써 보세요.
- docker compose `monitoring` 프로필이 있다면 Grafana "추천 서빙 개요" 대시보드에서 같은 현상을 확인합니다.

## 11. MyBatis 통계 쿼리 추가: "캠페인 성과"

**목표**: 운영자가 보는 숫자를 SQL로 만들기. 추천팀의 "성과 측정·개선" 업무입니다.

캠페인별로 기간 중 고정 노출된 상품의 노출 수, 클릭 수, CTR을 보여주는 `GET /api/stats/campaigns/{id}/performance`를 만듭니다.

- 이미 있는 것 (먼저 읽어 보기): 3단계부터 카드 `source`(`campaign_pin` 등)가 이벤트에 실려 웨어하우스 `stg.events.rec_source`까지 들어갑니다(`ingest_api_events.sql`). sample-shop도 이 값을 보냅니다. DEV_REPORT 3단계 ⑨에 `rec_source`별 CTR SQL 결과가 있습니다.
- 남은 문제 = 이 과제: `rec_source`만으로는 **어느 캠페인**인지 모릅니다(PIN 캠페인이 여러 개면 구분 불가). 그리고 그 숫자는 웨어하우스에만 있고 운영 콘솔에는 없습니다.
- 힌트
  - (a) 응답 아이템에 `campaignId`를 추가하고 → 이벤트 → `stg.events`까지 실어 보내기. 계약 세 곳(recommend-api 응답, EventRequest, ingest SQL)과 sample-shop을 바꿔야 합니다.
  - (b) pipeline에 `campaign_performance` 집계 단계를 추가해 서빙 DB에 적재하고, admin-console `StatsMapper.xml`에 조회 SQL과 엔드포인트를 추가합니다.
  - 귀속 관점에서 생각해 볼 것: PIN 상품을 캠페인 기간 전에도 알고리즘이 추천했다면, 그 클릭은 캠페인 덕분일까요? (증분 효과 = 캠페인 대상 홀드아웃 그룹이 필요)
- 확인: 통합 테스트에 테스트 데이터를 넣고 CTR 계산 결과를 검증합니다.

## 12. 낙관적 락 직접 깨뜨려 보기

1. 같은 캠페인을 두 터미널에서 `GET` → 둘 다 `version=0`
2. 터미널 1에서 `PUT ... "version":0` → 성공, version=1
3. 터미널 2에서 `PUT ... "version":0` → **409 VERSION_CONFLICT**
4. `/api/audit-logs?entityType=CAMPAIGN`에서 누가 무엇을 바꿨는지 확인합니다.
- 생각해 볼 것: 비관적 락(SELECT ... FOR UPDATE)으로 하면 무엇이 달라질까요? 모델 버전 전환(`ModelVersionMapper.pointerForUpdate`)은 왜 비관적 락을 쓸까요?

## 13. Redis 끄고 켜며 차이 보기

```bash
./gradlew :recommend-api:bootRun --args='--recsys.redis.enabled=false'   # 메모리 구현
```
- 같은 유저로 impression 이벤트를 3번 보내고 `after_purchase` 슬롯(하루 3회 제한)에서 상품이 빠지는지 확인합니다. 서버를 재시작하면 어떻게 되나요? Redis 모드에서는요?
- recommend-api를 포트를 바꿔 두 개 띄우고(`--server.port=8082 --recsys.redis.embedded=false`) 한쪽에 이벤트, 다른 쪽에 추천을 요청해 보세요. 메모리 모드와 Redis 모드의 결과가 왜 다른지 설명해 보세요.
- `/admin/realtime?userId=` 로 Redis에 쌓인 상태를 봅니다.

## 14. Airflow DAG 개선: 진짜 백필이 되게 만들기

**목표**: 스케줄러 친화적인 배치 만들기.

- 3단계에서 transform이 기준 시각(`--pipeline.transform.as-of=2026-11-20T00:00:00`)을 받게 됐고, DAG가 `{{ data_interval_end }}`를 넘깁니다.
  `airflow dags backfill recommendation_pipeline -s 2026-11-20 -e 2026-11-22`를 실행했을 때 날짜별로 다른 분할점과 모델 버전이 생기는지 확인합니다 (Docker가 있는 환경).
- 남은 문제: ingest는 아직 "전체 파일"을 읽습니다. as-of가 과거여도 그 이후 파일을 읽었다가 transform에서 버릴 뿐이라 비용이 큽니다. 기준일까지의 파일만 읽게 바꿔 보세요 (Snowflake라면 파티션/클러스터링 키로 기간을 자르는 것과 같은 문제).
- 생각해 볼 것: 백필한 과거 모델이 활성 버전을 덮어쓰면 안 됩니다. publish에 "기준일이 현재 활성 버전보다 과거면 전환하지 않음" 규칙을 어떻게 넣을까요?

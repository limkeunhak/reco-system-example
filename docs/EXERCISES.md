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

---

# 3단계 실습 (실무 운영 주제: 상품 메타, 요청 컨텍스트, 퍼널, 테마)

실제 게임 상점 추천을 운영할 때 자주 만나는 문제를 샘플에 작게 옮긴 과제입니다. 지금 샘플은 서빙·배치·운영 정책·A/B는 갖췄지만,
**상품 메타 경로, 요청 컨텍스트 필터, 퍼널 로그, 테마**는 비어 있거나 단순합니다. 추천 순서는 15 → 16 → 17 → 18 이고, 19~22는 관심 있는 것부터 해도 됩니다.
고친 것마다 회귀 테스트를 붙이고, 동작이 바뀌면 `README.md`, `docs/LEARNING.md`, `sample-shop/README.md`도 같이 고칩니다.

## 15. 요청 컨텍스트 필터: 국가·플랫폼별 판매 제한

**목표**: "이 유저에게 팔 수 없는 상품"을 요청 헤더로 거르기. 추천 품질 문제가 아니라 **판매 정책 위반** 문제입니다.

- 지금: 거르는 기준은 판매중지(`on_sale`), 보유 1회성, BLOCK 캠페인, 노출 빈도뿐입니다(`CandidatePostProcessor`). 요청에는 유저 id와 슬롯만 있습니다.
- 할 일
  - (a) 상품 마스터(`items.csv` → `item` 테이블, `db/serving-schema.sql`)에 `allowed_regions`, `allowed_platforms`(콤마 구분, 빈 값 = 전체)를 추가합니다. `GenerateStage`가 일부 상품에 값을 채우게 합니다. 테이블을 바꿨으니 `rm -rf data` 후 다시 만들어야 합니다.
  - (b) sample-shop이 `X-Region`, `X-Platform` 헤더를 recommend-api로 넘기고, recommend-api가 후보와 PIN 모두에 적용합니다(`CampaignRules.applyPins`도 "보여주면 안 되는 상품" 규칙을 지킵니다).
- 생각해 볼 것 (이 과제의 핵심): **헤더가 없으면?** 이 저장소의 기본은 fail-open이지만, 판매 제한을 열어 두면 못 사는 상품이 노출됩니다. "제한 있는 상품은 빼고 나머지는 보여준다"처럼 정하고, `recsys_context_missing_total{header}`로 세서 연동 실수를 바로 알 수 있게 하세요. 헤더 값의 대소문자·별칭(`KR`/`kr`/`KOR`)이 설정값과 다르면 조용히 안 걸러지는 것도 흔한 사고입니다.
- 확인: 헤더 있음 / 없음 / 잘못된 값 세 경우의 통합 테스트. 제한 상품이 PIN으로 걸려 있어도 빠지는지.

## 16. "API 장애"와 "정상 응답인데 0개"를 다르게 다루기

**목표**: 화면에 같은 "빈 영역"이어도 원인이 다르면 대응도, 담당자도 다릅니다.

- 지금: recommend-api 장애·타임아웃 → sample-shop이 기본 진열로 채움(2차 fallback). 후보 없음(`NO_CANDIDATES`) → 인기 상품으로 채움. 0개가 나오는 건 `SLOT_DISABLED`뿐입니다.
- 할 일
  - (a) sample-shop에 장애 시 동작 설정을 추가합니다: `default-display`(지금) / `hide`(추천 영역 비노출).
  - (b) 15번 필터나 BLOCK으로 **최종 결과가 0개**가 되는 경우를 만들고, 응답에 `fallbackReason=EMPTY_AFTER_FILTER`처럼 구분되는 사유를 넣습니다. sample-shop은 대체 문구를 보여줍니다.
  - (c) 메트릭: recommend-api `recsys_empty_result_total{slot,reason}`, sample-shop은 장애(`bff_fallback`)와 0개(`empty`)를 따로 셉니다.
- 확인: 모든 후보를 BLOCK한 경우와 recommend-api를 kill한 경우가 서로 다른 사유·메트릭으로 집계되는지. 둘 다 A/B 집계에 실험군 노출로 섞이지 않는지(`AbStats`).

## 17. 상품 메타 경로 분리 + "내용이 바뀌었을 때만" 반영

**목표**: 모델 배포와 상품 정보 갱신의 주기를 떼어 내기. 실무에서 상품 메타는 하루에도 여러 번 바뀌지만 모델은 하루 한 번 바뀝니다.

- 지금: `item` 테이블은 모델 `publish` 때만 갱신됩니다. 판매 종료를 반영하려면 모델까지 다시 배포해야 합니다. recommend-api는 60초마다 `item`을 다시 읽습니다(`CatalogService`).
- 할 일: pipeline에 `meta` 단계를 추가해 `items.csv`만 읽어 `item`을 갱신합니다(`java -jar pipeline.jar meta`).
- 실무에서 실제로 나는 사고: 원천 파일이 **내용 변경 없이** 다시 쓰이는 주기가 짧아지자(예: 하루 → 1시간), 파일 갱신 시각만 보고 도는 ETL이 매번 실행되며 서빙 DB를 반복해서 건드렸습니다. 그래서:
  - 파일 내용 해시(또는 행 단위 해시)를 `meta_sync_state`에 저장하고, 같으면 **DB를 쓰지 않고** 끝냅니다.
  - 같은 입력으로 두 번 돌려도 결과가 같아야 합니다(멱등). 중간에 실패하면 다시 돌리기만 하면 되게(트랜잭션 또는 스테이징 테이블 교체).
- 확인
  - `touch items.csv` 후 `meta` → 쓰기 0건 로그. 한 상품의 `on_sale`만 바꾼 뒤 `meta` → 1건 갱신.
  - 판매 종료가 추천에서 사라지기까지 걸린 시간을 재 봅니다(ETL 시간 + 최대 60초). 줄이려면 무엇을 바꿔야 할까요? (주기 단축 vs 변경 알림)
- 생각해 볼 것: 개발·스테이지·운영 환경이 있다면 "어느 환경의 원천 → 어느 환경의 DB"인지 매핑이 틀리는 것도 흔한 사고입니다. 설정을 어떻게 두면 실수하기 어려울까요?

## 18. 퍼널 4단계: 상점 입장 → 노출 → 클릭 → 구매

**목표**: CTR만이 아니라 "상점에 들어온 유저 중 몇 %가 추천으로 샀나"를 보기.

- 지금: 이벤트는 impression / click / purchase 세 종류입니다. 상점에 들어왔지만 추천을 못 본 유저는 기록이 없습니다.
- 할 일: `shop_enter` 이벤트를 추가합니다(sample-shop `EventTracker` → `/v1/events/batch` → `ingest_api_events.sql` → `stg.events`). 웨어하우스 SQL로 실험군·슬롯별 퍼널(입장 수, 노출 유저, 클릭률, 구매 유저 비율 PUR, CVR)을 만듭니다.
- 더 해 볼 것: **API 응답 ≠ 실제 노출**. sample-shop에 상점 쪽 후처리 필터(예: 특정 카테고리 숨김)를 넣으면, 응답에 있었지만 화면에 안 보인 상품이 생깁니다. 노출 로그를 서버 응답이 아니라 **화면에 그린 카드 기준**으로 찍어야 하는 이유를 확인하세요.
- 확인: 시뮬레이터 한 번 돌린 뒤 퍼널 숫자가 단계마다 줄어드는지, 응답 상품 수 > 노출 수가 되는지.

## 19. 중복 이벤트와 재처리

**목표**: "적어도 한 번" 전달에서 생기는 중복을 어디서 막는지 알기.

- 지금: 중복 제거는 `event_id` 기준입니다(`transform_clean.sql`, `QUALIFY ROW_NUMBER()`). 배치 이벤트 commit은 파일 기록 후 Redis 반영이라 원자적이지 않습니다(DEV_REPORT 4단계 한계 6).
- 할 일
  - sample-shop `EventForwarder`가 같은 배치를 재전송하도록 장애를 주입합니다(응답을 받은 뒤 일부러 다시 보내기). 웨어하우스 집계는 그대로인지, Redis 노출 횟수(빈도 제한)는 두 번 올라가는지 확인합니다.
  - 같은 날 `ingest transform`을 두 번 돌려도 집계가 같은지 확인합니다.
- 생각해 볼 것: 같은 `requestId`로 노출이 두 번 들어온 건 중복일까요, 유저가 화면을 다시 본 걸까요? 중복 기준 키를 무엇으로 할지가 정책입니다. Redis 쪽 중복은 어떻게 막을까요? (`SET NX`로 처리한 event_id 기록 + TTL)

## 20. 지면 하나에 테마 여러 개 + 조건 키 기반 MD Pick

**목표**: 실무 상점은 지면 하나에 "인기 상품", "나를 위한 추천", "운영자 추천" 같은 테마가 여러 줄로 붙습니다.

- 지금: 슬롯 하나 = 알고리즘 하나(`rec_slot.strategy`). 캠페인 타겟은 서버가 판정합니다(레벨·결제 등급).
- 할 일
  - (a) admin-console에 `rec_theme`(theme_id, slot_id, 알고리즘, 우선순위, 최대 개수 4)를 추가하고, 응답을 `themes: [{themeId, items}]`로 바꿉니다. 테마 사이 중복 상품 처리 규칙도 정하세요.
  - (b) MD Pick: 게임 서버가 유저 상황을 판단해 `conditionKey=new_user` 같은 키를 넘기면, 운영자가 그 키에 등록한 상품·순서가 우선 테마로 나갑니다.
- 생각해 볼 것: 캐시. 지금 L2 키는 `cand:{version}:{algo}:{user}`입니다. 조건 키가 붙으면 키에 넣을까요, 캐시 뒤에서 합칠까요? 운영자가 키에 상품을 바꿨을 때 몇 초 안에 반영돼야 할까요?
- 응답 형식이 바뀌므로 sample-shop 화면·이벤트(`themeId` 추가)·A/B 집계까지 같이 바뀝니다. 가장 큰 과제입니다.

## 21. 대체 상품 가격 밴드: 첫 구매 추천에 고가 상품이 끼는 문제

**목표**: 모델 점수만이 아니라 **상품 적합성 · 후보 수 · CTR**을 함께 보며 정책을 조정하기.

- 상황: 인기 상품이 판매 종료되면 Item CF 유사 상품으로 대체합니다. 그런데 유사 상품 중에 첫 구매용으로는 너무 비싼 상품이 섞입니다.
- 할 일: 판매 종료된 상품의 대체 후보를 원래 가격의 −30% ~ +50% 범위로 제한하는 필터를 추가합니다(밴드는 설정값으로).
- 실험: 시뮬레이터로 밴드 없음 / 좁은 밴드 / 넓은 밴드를 비교합니다. 고가 상품 노출 비율은 줄지만, 후보가 모자라 인기 상품 보충(`INSUFFICIENT_CANDIDATES`)이 늘고 CTR이 떨어질 수 있습니다. 표로 정리해 보세요.
- 확인: 가격 밴드 밖 상품이 대체 후보에 나오지 않는 단위 테스트.

## 22. 갱신 주기가 다른 테마: "최근 1시간 관심 집중 상품"

**목표**: 배치 없이 Redis만으로 만드는 통계형 추천. 그리고 "실시간 반영"과 "실시간 재학습"의 차이를 설명할 수 있게 되기.

- 할 일: 구매 이벤트마다 Redis에 분 단위 버킷 카운터(`trend:{yyyyMMddHHmm}:{itemId}`, TTL 2시간)를 올리고, 최근 60분 합과 그 전 60분 합의 증가율로 Top-N을 만듭니다. `event_tab` 슬롯 전략으로 연결합니다.
- 비교해 볼 것: 이 저장소에서 "실시간"인 것은 무엇이고 아닌 것은 무엇인가요?
  - 실시간: 구매 즉시 `user_owned_item` 반영, Redis 최근 행동 → model-server 재랭킹, 이 과제의 1시간 트렌드
  - 배치: 모델 학습(BPR, Item CF), 일간 인기도
- 확인: 시뮬레이터에서 특정 상품의 구매만 늘린 뒤 몇 분 안에 Top-N에 올라오는지. Redis를 끄면 이 테마는 어떻게 되어야 할까요? (fail-open: 일간 인기로 대체 + 메트릭)

# 추천 시스템 학습 가이드

백엔드 개발자가 추천팀에 와서 가장 먼저 알아야 할 개념들을 정리했습니다. 개념마다 **이 프로젝트의 어느 파일에 구현돼 있는지** 함께 적었습니다.
읽는 순서를 추천하면: 1장(큰 그림) → 코드를 직접 따라가기(10장의 표, 2단계는 16장) → 나머지 장을 필요할 때마다.

---

## 1. 큰 그림: 추천 시스템은 "데이터 파이프라인 + 모델 + 서빙"이다

추천팀 백엔드 업무의 대부분은 모델 수식이 아니라 다음 질문들입니다.

1. 로그가 빠짐없이, 중복 없이 모이는가? (수집·적재)
2. 학습 데이터가 미래를 엿보지 않는가? (피처·누수)
3. 새 모델이 기존보다 나은지 어떻게 아는가? (평가·A/B)
4. 새 모델을 안전하게 배포하고, 문제가 생기면 되돌릴 수 있는가? (버전 관리)
5. DB가 느려지거나 모델 데이터가 비어도 게임 화면이 깨지지 않는가? (서빙 안정성)

```
[로그 수집] → [적재(raw)] → [정제·피처(stg/feat)] → [학습] → [오프라인 평가] → [배포(버전)] → [서빙 API] → [노출/클릭/구매 로그] ─┐
     ▲                                                                                                                      │
     └──────────────────────────────────────────── 피드백 루프 ────────────────────────────────────────────────────────────────┘
```

| 단계 | 이 프로젝트 | 실무에서 흔한 구성 |
|---|---|---|
| 수집 | `POST /v1/events` → JSONL 파일 (`FileEventSink`) | 클라이언트/게임 서버 → Kafka → S3 |
| 적재 | DuckDB `read_csv`/`read_json` (`ingest.sql`) | Snowflake Stage + `COPY INTO`, Snowpipe |
| 정제·피처 | DuckDB SQL (`transform_*.sql`) | Snowflake SQL + dbt, Task/Airflow 스케줄 |
| 학습 | Java로 직접 구현 (`model/`) | Python(PyTorch, implicit, LightFM), Spark, SageMaker |
| 배포 | 서빙 DB에 버전 컬럼과 함께 적재 + 포인터 전환 | 동일한 패턴 + 모델 레지스트리(MLflow 등) |
| 서빙 | Spring Boot + Caffeine + Resilience4j | 동일 + Redis/피처스토어 + 실시간 랭킹 모델 서버 |

---

## 2. 후보 생성 → 필터링 → 랭킹(재정렬)

상품이 수만~수백만 개라면 매 요청마다 전부 점수를 매길 수 없습니다. 그래서 단계를 나눕니다.

| 단계 | 목적 | 이 프로젝트 |
|---|---|---|
| **후보 생성 (candidate generation / retrieval)** | 전체에서 "그럴듯한" 수십~수백 개를 싸게 고른다 | 배치에서 유저별 Top-50을 미리 계산 — `TrainStage.java`, `ItemCfModel.recommend`, `BprMfModel.recommend` |
| **필터링** | 보여주면 안 되는 것을 뺀다 (판매 중지, 이미 보유, 지면 정책) | 배치에서 한 번 (`TrainingData.recommendable`), 서빙에서 최신 상태로 한 번 더 (`CandidatePostProcessor.filter`) |
| **랭킹 (ranking)** | 남은 후보를 정밀하게 정렬한다 (보통 무거운 ML 모델) | 이 프로젝트는 후보 점수를 그대로 씁니다 (한계. 실시간 재랭킹은 13장 model-server, 직접 해 보기는 과제 #8) |
| **재정렬 (re-ranking)** | 다양성·비즈니스 규칙 반영 | 카테고리당 최대 N개 — `CandidatePostProcessor.take` |
| **채우기 (fallback)** | 개수가 모자라면 인기 상품으로 | `CandidatePostProcessor.process` 3·4단계 |

**다양성과 개인화의 트레이드오프** (3단계에서 바꾼 정책): 채우는 순서는 ① 개인화 후보(카테고리 상한 지킴) → ② 남은 개인화 후보(상한 해제) → ③ 인기 목록입니다.
예전에는 ①과 ② 사이에 인기 목록이 들어가서, 개인화 후보가 충분한데도 선호가 2~3개 카테고리에 몰린 유저에게 인기 상품이 섞였습니다. 그 결과:
- fallback 비율(장애 감시 지표)이 "다양성 때문에" 올라가 장애 신호가 흐려졌고
- A/B 실험군(item_cf)에 인기도 추천이 섞여 알고리즘 비교가 오염됐습니다.
지금은 개인화 결과를 다 쓰고도 모자랄 때만 fallback(`INSUFFICIENT_CANDIDATES`)입니다. 대신 후보가 한 카테고리에 몰린 유저는 다양성 상한이 지켜지지 않을 수 있습니다.
다양성이 더 중요하다면 "다양성 때문에 넣은 인기 상품"을 `DIVERSITY_FILL` 같은 별도 사유로 구분하거나, 배치 후보 단계에서 카테고리를 섞어 뽑아야 합니다.

**왜 서빙에서 필터를 또 하나?** 후보는 하루 한 번 만들지만 판매 상태와 보유 여부는 계속 바뀌기 때문입니다.
"배치는 넉넉히(50개) 뽑고, 서빙은 최신 상태로 걸러서 10개를 낸다"가 기본 패턴입니다.
이 프로젝트에서는 구매 이벤트가 들어오면 `user_owned_item`에 바로 반영합니다 (`EventService.collect`). 그래서 방금 산 코스튬은 다음 요청부터 추천에서 빠집니다.

---

## 3. 협업 필터링 (Collaborative Filtering)

"나와 취향이 비슷한 사람들의 행동"으로 추천합니다. 상품 내용(설명, 태그)을 몰라도 됩니다.

### 3.1 Item-based CF — `pipeline/.../model/ItemCfModel.java`
- 상품을 "유저별 점수 벡터"로 보고, 두 상품 벡터의 **코사인 유사도**를 구합니다. 같은 유저들이 같이 소비한 상품일수록 유사합니다.
- **shrinkage**: 공동 소비 유저가 2~3명뿐인 쌍은 우연히 유사도가 높게 나옵니다. 그래서 `co/(co+λ)`를 곱해 깎습니다 (`pipeline.train.cf-shrinkage`).
- 유저 추천: 유저가 본 상품들의 이웃을 점수로 가중합합니다.
- 장점: 설명하기 쉽고("이 상품을 산 사람이 함께 산 상품"), 상품 수가 유저 수보다 적고 안정적이라 미리 계산해 두기 좋습니다.
- 연관 상품 API(`/v1/items/{id}/similar`)도 이 유사도 표를 그대로 씁니다.

### 3.2 행렬분해 (Matrix Factorization) — `pipeline/.../model/BprMfModel.java`
- 유저와 상품을 각각 32차원 벡터로 놓고, 내적을 선호도로 봅니다.
- **BPR 손실**: implicit feedback에는 "싫어요"가 없습니다. 그래서 점수를 맞히는 대신 "반응한 상품 > 아무 상품" 이라는 **순서**를 학습합니다 (음성 샘플링).
- 장점: 직접 같이 산 적이 없어도 "취향 공간"에서 가까우면 추천됩니다. 이 프로젝트의 평가에서도 NDCG가 가장 높았습니다.
- 단점: 하이퍼파라미터에 민감하고, 결과를 설명하기 어렵고, 학습 이력이 없으면 벡터가 없습니다.

### 3.3 인기도 (베이스라인) — `pipeline/.../model/PopularityModel.java`
- 최근 30일, 시간 감쇠(7일) 가중 인기 순위입니다.
- 단순하지만 강력합니다. 새 모델은 **반드시 이것과 비교**해야 합니다. 이 프로젝트의 배포 게이트에도 "인기도보다 나빠지면 배포 거부" 규칙이 있습니다 (`PublishStage.validate (e)`).

---

## 4. Implicit feedback (암묵적 피드백)

게임 상점에는 별점이 없습니다. 노출, 클릭, 구매 같은 **행동**으로 선호를 추정해야 합니다.

| 고민 | 이 프로젝트의 선택 | 위치 |
|---|---|---|
| 행동마다 무게가 다르다 | 클릭 1점, 구매 5점 | `transform_features.sql` (`click-weight`, `purchase-weight`) |
| 오래된 행동은 덜 중요하다 | `exp(-경과일/30)` 감쇠 | 같은 파일, `DATEDIFF` 부분 |
| 노출만 되고 반응이 없으면? | 점수에서 제외 ("싫어함"이 아니라 "못 봤음"일 수 있음) | `HAVING ... > 0` |
| CTR이 노출 수가 적은 상품에서 튄다 | 베이지안 스무딩 `(클릭+1)/(노출+20)` | `item_popularity` |
| 지저분한 로그 | `event_id` 중복 제거(`QUALIFY`), 타입 정규화, 참조 무결성 | `transform_clean.sql` |

**노출 편향 (exposure bias)**: 유저는 보여준 것만 클릭할 수 있습니다. 합성 데이터도 절반은 "인기 상품 위주 노출"로 만들었습니다.
그래서 인기 상품이 더 많이 클릭되는 건 자기강화 효과일 수 있습니다. 실무에서는 노출 로그를 함께 쌓아 이 편향을 보정합니다 (IPS 등).

---

## 5. Cold start

| 종류 | 상황 | 이 프로젝트의 대응 | 위치 |
|---|---|---|---|
| 유저 cold start | 신규 가입, 이력 없음 | 후보가 없으면 인기도로 채우고 `fallbackReason=NO_CANDIDATES`로 표시 | `RecommendationService.recommend` |
| 아이템 cold start | 신상품 (최근 30일 출시 15%) | CF 유사도가 없음 → 연관 상품은 같은 카테고리 인기 상품으로 채움 | `SimilarItemService.similar` |
| 시스템 cold start | 모델이 아직 없음 | `NO_ACTIVE_MODEL` + health `OUT_OF_SERVICE` | `ModelHealthIndicator` |

평가 리포트의 `segment = cold` 표를 보면 item_cf, bpr_mf, popularity의 점수가 같습니다. 개인화 모델도 cold 유저에게는 결국 인기도를 내보내기 때문입니다.
이 구간을 개선하려면 가입 정보(레벨, 결제 등급) 같은 **콘텐츠/속성 기반** 모델이 필요합니다 (과제 #4).

**신규 유저가 행동하면 다음 배치에서 개인화된다** (3단계에서 고친 흐름): 유저 마스터(`raw.users`)는 하루 한 번 스냅샷이라, 그 사이 가입한 유저는 마스터에 없습니다.
예전 transform은 `JOIN raw.users`로 이런 유저의 이벤트를 조용히 버렸습니다. 그래서 cold-start 유저가 아무리 클릭해도 계속 cold였습니다.
지금은 `LEFT JOIN`으로 이벤트를 남기고 `is_new_user`로 표시하며, transform 로그에 "유저 마스터에 없는 신규 유저 N명의 이벤트 M건 포함"을 남깁니다.
학습에 필요한 것은 유저 속성이 아니라 행동이기 때문입니다. 다음 배치에서 그 유저의 Item-CF/BPR 후보가 생기고, 응답의 `NO_CANDIDATES`가 사라집니다.

---

## 6. 오프라인 평가 vs 온라인 A/B 테스트

### 6.1 오프라인 평가 — `pipeline/.../eval/RankingMetrics.java`, `stage/EvaluateStage.java`
과거 데이터로 "이 모델이 미래 행동을 맞혔을까?"를 채점합니다.

| 지표 | 의미 | 주의 |
|---|---|---|
| Precision@K | 추천 K개 중 정답 비율 | 정답이 적은 유저는 상한이 낮다 |
| Recall@K | 정답 중 K개 안에 든 비율 | 정답이 많으면 낮아진다 |
| NDCG@K | 정답이 **위쪽**에 있을수록 높다 | 상점 UI는 위·왼쪽부터 보므로 실무에서 가장 많이 본다 |
| HitRate@K | 하나라도 맞혔는가 | 직관적이라 보고용으로 좋다 |
| Coverage | 추천에 등장한 서로 다른 상품 비율 | 인기도는 0.04 — 모두에게 같은 상품을 보여준다는 뜻 |

**공정한 비교 조건**: 모든 모델에 서빙과 같은 규칙(보유 상품 제외, 부족분 인기도 채우기)을 적용했습니다. 무작위(`random`) 베이스라인도 함께 넣어 지표가 정상 범위인지 확인합니다.

### 6.2 온라인 A/B 테스트 — `recommend-api/.../experiment/ExperimentAssigner.java`
오프라인 지표가 좋아도 실제 매출·CTR이 오른다는 보장은 없습니다 (노출 편향, UI 위치 효과, 신기함 효과 등). 그래서 실제 트래픽을 나눠 비교합니다.

- **해시 버킷팅**: `MD5(salt:userId) mod 100`. 같은 유저는 항상 같은 그룹입니다. 상태를 저장할 필요가 없고 서버가 여러 대여도 결과가 같습니다.
- **salt = 실험 이름**: 실험마다 유저가 독립적으로 섞이게 합니다 (`ExperimentAssignerTest.differentSaltShufflesUsers`).
- **기록**: 응답의 `requestId`, `experiment.group`, `modelVersion`과 카드의 `position`, `source`를 클라이언트(게임 서버)가 이벤트에 실어 보냅니다 → `api-events/*.jsonl` → `raw.events` → `stg.events`의 `request_id`, `experiment_group`, `model_version`, `position`, `rec_source` 컬럼 (`ingest_api_events.sql`).
  웨어하우스에서 그룹별 CTR과 구매 전환율, 위치별 CTR, 캠페인 고정(`rec_source='campaign_pin'`)과 알고리즘 추천의 성과를 SQL로 비교할 수 있습니다 (과제 #5).
  (1·2단계에서는 ingest가 이 값들을 버렸습니다. 3단계에서 sample-shop의 A/B 분석과 맞추면서 웨어하우스까지 가져오게 고쳤습니다.)
- 설정 실수(구간 겹침, 빈 구간)가 있으면 서버가 기동하지 않습니다 (fail-fast).
- 실무에서 추가로 고려할 것: 표본 크기와 검정력 계산, 실험 기간(요일 효과), SRM(그룹 비율 불일치) 검사, 여러 실험 레이어링.

---

## 7. 피처·학습 데이터 누수 (Data Leakage)

**누수**란 학습할 때 "예측 시점에는 알 수 없는 정보"가 섞이는 것입니다. 이러면 오프라인 점수가 실제보다 좋게 나오고, 배포하면 성능이 떨어집니다.

이 프로젝트에서 누수를 막는 지점:

1. **시간 기준 분할 + 배치 기준 시각(as-of)** (`transform_clean.sql`, `feat.split_info`): 랜덤 분할이 아니라 `[as-of − 14일, as-of)`를 test로 둡니다.
   as-of는 기본이 "배치 실행 시각"이고 `--pipeline.transform.as-of=...`로 고정할 수 있습니다. as-of 이후 이벤트는 버립니다.
   예전에는 `MAX(ts)`를 기준으로 썼는데, 시계가 틀린 기기의 미래 이벤트 한 건이 cutoff를 밀어 test가 비는 문제가 있었습니다.
   그래서 API도 서버 시각보다 5분 넘게 미래인 이벤트를 400 `INVALID_TS`로 거부합니다. 재현성이 필요하면 as-of를 고정하세요 (실행 시각에 따라 분할 경계가 몇 분씩 움직입니다).
2. **피처 기준 시각** (`transform_features.sql`의 `ref_ts`): 평가용 피처는 시간 감쇠, 인기도 기간, 보유 상품을 **분할점 기준**으로 계산합니다. 서빙용은 as-of 기준입니다.
3. **모델을 두 번 학습** (`TrainStage`): `eval` 모델은 train 기간만으로 학습해 평가에 쓰고, `serve` 모델은 전체 기간으로 다시 학습해 배포합니다. 평가에 쓴 모델을 그대로 배포하면 최근 14일을 놓치고, 배포 모델로 평가하면 누수입니다.
4. **평가 시 보유 상품도 분할점 기준** (`feat.user_owned_item`, suffix 없음).
5. **마스터 테이블의 시점 누수**: `stg.items`는 "지금"의 상품 마스터입니다. 평가용 학습·평가에서 test 기간에 출시된 신상품까지 후보로 쓰면, 학습 시점에는 존재하지도 않던 상품을 아는 셈입니다.
   그래서 평가 경로는 `released_at <= cutoff` 상품만 씁니다 (`TrainingDataLoader`, `EvaluateStage`). 판매 상태처럼 바뀌는 속성은 변경 이력(SCD, Slowly Changing Dimension, 예: 유효 시작/종료일 컬럼)이 있어야 "그 시점의 값"으로 정확히 되돌릴 수 있습니다. 이 프로젝트는 출시일만 반영했습니다.

흔한 누수 실수: 전체 기간 인기도를 피처로 쓰기, 유저 통계(총 구매 수)를 미래 포함해서 계산하기, 정답 이벤트와 같은 세션의 다른 이벤트를 피처로 쓰기.

---

## 8. 모델 버전 관리와 배포

`pipeline/.../stage/PublishStage.java`, `support/ServingModelRegistry.java`, `db/serving-schema.sql`

```
① 새 버전 v2 데이터를 v1 "옆에" 적재  (rec_* 테이블은 모두 model_version 컬럼을 가짐. v1은 계속 서빙 중)
② 검증: 건수 정합성 / 인기 목록 최소 개수 / 유저 커버리지 / 참조 무결성 / 품질 게이트(NDCG)
③ 통과 → active_model_version 한 행을 트랜잭션으로 UPDATE (블루/그린 전환)
   실패 → model_version.status = FAILED, 포인터 그대로, 종료 코드 3
④ API: 5초마다 포인터 폴링 → 새 버전 인기 목록을 먼저 로드해 보고 → AtomicReference 교체 → 캐시 비우기
⑤ 롤백 = 포인터를 previous_version으로 (`rollback` 명령)
⑥ 최근 3개 + 활성/직전 버전만 남기고 정리 (PURGED)
```

- **원자성**: API는 요청마다 포인터가 가리키는 버전의 행만 읽습니다. 반쯤 적재된 데이터를 볼 수 없습니다.
- **카탈로그 먼저**: API는 버전을 바꾸기 직전에 상품 마스터를 다시 읽습니다. 새 버전 후보에 신상품이 있으면 카탈로그가 그 상품을 먼저 알아야 필터에서 버려지지 않습니다 (`ActiveModelHolder.refresh`).
- **실패 정리**: 적재·검증 도중 실패하면 FAILED로 표시하고 행을 지웁니다. 프로세스가 죽어 STAGED로 남은 고아 버전은 다음 cleanup이 정리합니다. 롤백은 "대상 확인 → 전환"을 한 트랜잭션과 포인터 잠금 안에서 합니다.
- **API 쪽 방어**: 포인터가 가리키는 버전의 인기 목록이 비어 있으면 전환을 거부합니다 (`ActiveModelHolder.refresh`, 통합 테스트 `hotSwapsModelVersionWithoutRestart`).
- **실무와의 차이**: 서버 여러 대가 각자 폴링하므로 전환 시점이 최대 5초 어긋납니다. 행 단위 적재 대신 테이블 교체(`RENAME TABLE`)나 파티션 교체를 쓰기도 합니다. 모델 레지스트리(MLflow)에 학습 코드 버전, 데이터 스냅샷, 지표를 같이 남깁니다.

---

## 9. 서빙 안정성

"틀린 추천"보다 "응답 없음"이 훨씬 나쁩니다. 상점 화면이 비거나 로딩이 걸리기 때문입니다.

| 장치 | 무엇을 막나 | 위치 |
|---|---|---|
| Caffeine 로컬 캐시 (키에 버전 포함) | 같은 유저 반복 조회로 DB 부하 | `service/RecCaches.java` |
| 쿼리 타임아웃 1초, 커넥션 획득 1초 | 느린 DB가 톰캣 스레드를 다 잡아먹음 | `application.yml` (`spring.jdbc.template.query-timeout`, `hikari.connection-timeout`) |
| 서킷브레이커 | 장애 중인 DB를 계속 두드려 회복을 방해 + 대기 시간 누적 | `RecommendationService.protect`, `resilience4j.*` |
| 메모리 보관 인기 목록 (last-known-good) | DB가 죽어도 fallback은 나간다 | `model/ModelSnapshot.java` |
| fail-open (보유 상품 조회 실패 시 필터 생략) + `recsys_fail_open_total{dependency}` 메트릭·경고 로그 | 부가 기능 장애가 핵심 기능을 죽임. 단, "이미 산 상품이 다시 보이는" 상황은 감지해야 함 | `RecommendationService.recommend`, `RecMetrics.failOpen` |
| 입력 검증 + 일관된 에러 형식 | 잘못된 입력이 500이나 내부 정보 노출로 이어짐 | `GlobalExceptionHandler.java`, `ApiError` |
| requestId (MDC) | 장애 추적 | `web/RequestIdFilter.java` |
| graceful shutdown | 배포 중 처리하던 요청 유실 | `server.shutdown: graceful` |
| 커스텀 메트릭 | fallback 비율 급증, 지연 증가 감지 | `ops/RecMetrics.java` |
| health 지표 | 모델이나 상품 마스터가 없는 인스턴스로 트래픽이 가지 않게 | `ops/ModelHealthIndicator.java` |
| 장애 주입 | 위 장치가 실제로 동작하는지 확인 | `repository/ChaosMonkey.java`, `POST /admin/chaos` |

**fallback 사유를 구분해서 기록하는 이유**: fallback 비율이 올랐을 때 원인을 바로 알 수 있습니다. `NO_CANDIDATES`가 늘었다면 신규 유저 유입이나 배치 누락이고, `CIRCUIT_OPEN`/`DB_ERROR`라면 인프라 문제입니다.
Prometheus 쿼리 예: `sum by (reason) (rate(recsys_recommendations_total{fallback="true"}[5m]))`

---

## 10. 개념 → 파일 매핑 요약

| 개념 | 파일 |
|---|---|
| 합성 데이터와 숨은 선호 패턴 | `pipeline/.../stage/GenerateStage.java` |
| 적재 (Stage/COPY INTO 대응) | `pipeline/src/main/resources/sql/ingest.sql`, `ingest_api_events.sql`, `IngestStage.java` |
| 정제, 시간 분할, 정답 | `sql/transform_clean.sql` |
| implicit 점수, 인기도, 보유 상품 | `sql/transform_features.sql` |
| 인기도 / Item-CF / BPR-MF | `pipeline/.../model/PopularityModel.java`, `ItemCfModel.java`, `BprMfModel.java` |
| eval/serve 두 번 학습 | `pipeline/.../stage/TrainStage.java` |
| 랭킹 지표 | `pipeline/.../eval/RankingMetrics.java` (+ `RankingMetricsTest`) |
| 모델 비교 리포트 | `pipeline/.../stage/EvaluateStage.java` → `data/reports/evaluation.md` |
| 버전 적재·검증·전환·롤백·정리 | `PublishStage.java`, `ServingModelRegistry.java`, `RollbackStage.java` |
| 서빙 스키마 | `db/serving-schema.sql` |
| 서빙 흐름 | `recommend-api/.../service/RecommendationService.java` |
| 필터·다양성·fallback | `recommend-api/.../service/CandidatePostProcessor.java` (+ 테스트) |
| 연관 상품 | `recommend-api/.../service/SimilarItemService.java` |
| A/B 버킷팅 | `recommend-api/.../experiment/ExperimentAssigner.java` (+ 테스트) |
| 핫스왑 | `recommend-api/.../model/ActiveModelHolder.java` |
| 이벤트 수집과 피드백 루프 | `EventService.java`, `FileEventSink.java` → `ingest_api_events.sql` |
| 캐시 / 서킷 / 메트릭 / health | `RecCaches.java`, `application.yml`, `RecMetrics.java`, `ModelHealthIndicator.java` |
| 운영 API | `web/AdminController.java` |

---

## 11. 실무(팀 스택)와의 차이

| 주제 | 이 프로젝트 | 실무 |
|---|---|---|
| **웨어하우스** | DuckDB 파일, 프로세스 내부에서 실행 | **Snowflake**: 스토리지와 컴퓨트 분리, **Virtual Warehouse** 크기(XS~6XL)로 속도와 비용 조절, 쿼리 시간 단위 과금. 적재는 **Stage**(S3 등 외부 위치) + **`COPY INTO`**(이미 적재한 파일은 메타데이터로 기억해 증분 적재) 또는 **Snowpipe**(파일 도착 시 자동 적재). 정기 SQL은 **Task**(+Stream으로 변경분만 처리)나 dbt. 큰 테이블은 `CLUSTER BY`, Time Travel로 과거 시점 조회 |
| SQL 호환 | `QUALIFY`, `DATEDIFF('second', a, b)`, `INTERVAL '14 days'`는 양쪽에서 동작 | `read_csv`/`read_json`(DuckDB 전용) → Stage + `COPY INTO`로 바꾼다. `CREATE OR REPLACE TABLE ... AS`는 둘 다 지원 |
| **스케줄러** | CLI 인자로 단계 실행, 종료 코드 | **Airflow** DAG: 단계별 Task, 재시도, SLA 알림, 백필(과거 날짜 재실행), 단계 간 데이터 의존성 센서 |
| 학습 | Java로 직접 구현, 메모리 한 번에 | Python 생태계(PyTorch, implicit, LightFM), GPU, 분산 학습(Spark), 하이퍼파라미터 탐색 |
| **피처스토어** | 없음 (배치 테이블 + Redis 실시간 피처 몇 개) | Feast, Tecton, 사내 피처스토어: 학습과 서빙에서 **같은 피처 정의**를 쓰게 해 training-serving skew를 막는다. 오프라인(웨어하우스)과 온라인(Redis 등) 스토어를 함께 둔다 |
| **실시간 추천** | 구매 시 보유 상품 즉시 반영 + Redis 최근 행동 → model-server 재랭킹 (2단계) | Kafka + Flink로 세션 내 최근 클릭을 실시간 피처화, 요청 시점에 랭킹 모델 추론 (Triton, TF Serving, ONNX Runtime) |
| **대규모 서빙** | 단일 인스턴스, L1 Caffeine + L2 Redis (2단계) | 여러 인스턴스 + 로드밸런서, L1(로컬) + L2(Redis) 캐시, 후보 테이블을 KV 스토어(Redis/DynamoDB)에 둠, ANN 벡터 검색(FAISS, Milvus), 오토스케일링, p99 지연 SLO |
| 이벤트 수집 | 동기 파일 쓰기 | 비동기 Kafka 프로듀서, 스키마 레지스트리, 정확히 한 번(exactly-once) 처리, 개인정보 마스킹 |
| 운영 엔드포인트 | 인증 없음 | 사내망 + 인증, 감사 로그 |
| 모델 거버넌스 | `model_version` 테이블 | MLflow 같은 모델 레지스트리, 승인 워크플로, 카나리 배포(트래픽 1% → 10% → 100%) |

---

## 12. 운영 콘솔: "운영 목적" 을 추천에 반영하기 (2단계)

모델은 "유저가 좋아할 것" 을 고르지만, 게임팀에는 그 밖의 목적이 있습니다. 신규 패키지 런칭, 시즌 이벤트, 품절 임박 상품 노출 중단, 고과금 유저 전용 혜택 같은 것들입니다.
추천팀의 일은 모델과 이 운영 의도를 **안전하게** 섞는 것입니다. 운영 콘솔(`admin-console`)이 그 도구입니다.

| 운영 기능 | 의미 | 위치 |
|---|---|---|
| 슬롯(지면) | 화면마다 전략(실험/고정 알고리즘), 노출 개수, 다양성, 재랭킹 사용, 노출 빈도 제한 | `admin-console/.../slot/Slot.kt`, `rec_slot` |
| 캠페인 | 기간 + 대상 유저 조건(레벨, 결제 등급) + 상품별 PIN(고정 위치)/BOOST(점수 배수)/BLOCK(제외) | `campaign/CampaignEntities.kt`, `CampaignRules.kt`, `CampaignApi.kt` |
| 실험 | A/B 그룹과 트래픽 비율. DRAFT → RUNNING → STOPPED, 동시에 하나만 RUNNING, 진행 중 수정 불가 | `experiment/Experiment.kt` |
| 모델 버전 | 목록과 오프라인 지표, 활성 버전 전환, 롤백 | `model/ModelVersion.kt` + `ModelVersionMapper.xml` |
| 감사 로그 | 누가 언제 무엇을 바꿨나 (변경과 같은 트랜잭션으로 기록) | `audit/Audit.kt` |

### 12.1 서빙에 어떻게 반영되나 — `recommend-api/.../config/ServingConfigHolder.java`, `service/CampaignRules.java`
- recommend-api는 5초마다 `GET /internal/serving-config`를 호출합니다. 내용이 같으면 ETag 덕분에 304(본문 없음)를 받습니다. 바뀌었으면 검증한 뒤 AtomicReference로 한 번에 교체합니다. 그래서 **재시작 없이** 반영됩니다.
- 왜 DB를 직접 읽지 않고 API를 거치나? 서비스 경계 때문입니다. 테이블 구조를 바꿔도 JSON 계약만 지키면 되고, 서빙 서버 수십 대가 운영 DB를 직접 두드리지 않습니다.
- admin-console이 죽으면 **마지막으로 받은 설정을 계속 씁니다** (last-known-good). 운영 콘솔 장애가 추천 장애로 번지지 않게 하려는 것입니다.
- 아직 시작 전인(SCHEDULED) 캠페인도 미리 내려받습니다. 기간 판단은 요청 시각으로 하므로, 10:00 시작 캠페인은 폴링 주기와 상관없이 정확히 10:00에 켜집니다.
- 적용 순서: 후보 → (재랭킹) → BOOST → 필터(+BLOCK, 노출 빈도) → 다양성 → 인기도 채움 → PIN 삽입.
  PIN은 다양성 상한은 무시하지만, "보여주면 안 되는 상품" 규칙(판매 중지, 이미 보유한 1회성, BLOCK, 지면 허용 카테고리)은 지킵니다.
- 충돌 규칙: 같은 위치 PIN은 priority가 높은 쪽이 이깁니다. BLOCK은 PIN/BOOST보다 우선합니다. BOOST가 여러 개면 곱하지 않고 최대 배수 하나만 씁니다.
- 대상 조건이 있는 캠페인인데 유저 정보를 모르면 적용하지 않습니다. 잘못 보여주는 것보다 안 보여주는 쪽이 안전합니다.
- **캠페인은 A/B 실험의 모든 그룹에 똑같이 적용됩니다.** 그래야 실험 결과가 "알고리즘 차이"로만 남습니다. 운영 개입이 크면 실험 해석이 어려워진다는 점도 기억하세요.

### 12.2 JPA vs MyBatis — 언제 무엇을 쓰나
| 상황 | 선택 | 이 프로젝트 |
|---|---|---|
| 이 서비스가 소유한 엔티티의 생성/수정/삭제 | **JPA** | 슬롯, 캠페인, 실험, 감사 로그 쓰기 |
| 항상 같이 저장/삭제되는 부모-자식 (애그리거트) | **JPA** 연관관계 + cascade + orphanRemoval | 캠페인 ↔ 캠페인 상품, 실험 ↔ 그룹 |
| 동시 수정 충돌 | **JPA** `@Version` (+ 요청 version 비교) | `checkVersion`, 409 `VERSION_CONFLICT` |
| 조건 조합이 많은 목록 검색 + 페이지네이션 | **MyBatis** 동적 SQL | `CampaignQueryMapper.xml` (상태 계산, 상품 역검색, 액션별 개수) |
| 집계·통계 | **MyBatis** | `StatsMapper.xml` |
| 다른 시스템이 소유한 테이블 | **MyBatis** (엔티티로 만들지 않는다) | pipeline 소유의 `model_version`, `item` |

- N+1 문제: 캠페인 100개의 상품을 `c.items`로 하나씩 꺼내면 SELECT가 101번 나갑니다. 서빙 설정 조회는 `join fetch` 한 번으로 해결했습니다 (`CampaignRepository.findServable`).
- `open-in-view: false`: 컨트롤러까지 DB 세션을 끌고 가지 않습니다. 지연 로딩은 서비스(@Transactional) 안에서만 일어나야 합니다.
- 낙관적 락의 두 층: JPA `@Version`은 "거의 동시에 커밋"된 두 요청만 잡습니다. 운영자 A가 화면을 열어 두고 5분 뒤 저장하는 사이에 B가 먼저 저장한 경우는 **요청에 실린 version**을 비교해야 잡힙니다.

### 12.3 Kotlin + Spring 에서 주의할 점
- Kotlin 클래스는 기본이 `final`이라 스프링 프록시(@Transactional)와 JPA 지연 로딩 프록시를 만들 수 없습니다. 그래서 `plugin.spring`과 `allOpen`(@Entity)을 씁니다 (`admin-console/build.gradle.kts`).
- JPA는 인자 없는 생성자가 필요합니다 → `plugin.jpa`.
- 엔티티는 `data class`로 만들지 않습니다. equals/hashCode가 모든 필드를 쓰면 지연 로딩과 연관관계에서 문제가 생깁니다. 대신 일반 `class`와 `var`를 씁니다.
- MyBatis 결과는 기본값이 있는 `data class`(no-arg 생성자 자동 생성)로 받고, `map-underscore-to-camel-case`로 컬럼과 필드를 매핑합니다.

---

## 13. 모델 서빙을 별도 서버로 떼는 이유 (2단계)

`model-server/` (Python FastAPI), 호출 쪽은 `recommend-api/.../service/ModelServerClient.java`

**배치 추천의 한계**: 후보는 어제까지의 행동으로 만들어집니다. 유저가 방금 펫을 두 번 클릭해도 다음 배치까지는 반영되지 않습니다.
**실시간 재랭킹**: 배치 후보 상위 50개를 받아 "지금" 정보로 순서만 다시 정합니다.

```
final = 0.5 · batch(후보 안에서 0~1 정규화)
      + 0.3 · session(최근 행동 상품 벡터 평균과의 코사인, 음수는 0)
      + 0.2 · user(σ(p_u·q_i + b_i), BPR 장기 취향)
최근 행동이 없으면 session 항을 빼고 가중치를 다시 나눈다. 벡터가 없는 신상품은 다른 후보의 평균을 준다.
```
(`model-server/app/rerank.py`. 벡터는 pipeline train 단계가 `data/models/<버전>/bpr_mf.json`으로 내보냅니다 — `pipeline/.../support/ModelFiles.java`)

| 왜 분리하나 | 대가와 대응 |
|---|---|
| 모델 코드를 학습 코드와 같은 언어(Python)로 → 학습과 서빙의 계산이 달라지는 문제(training-serving skew) 감소 | 네트워크 홉이 하나 늘어남 → **타임아웃 100ms** |
| 자원 특성이 다름 (API는 I/O, 모델은 CPU/GPU) → 따로 스케일링 | 서버가 죽을 수 있음 → **서킷브레이커** (죽은 서버를 매번 100ms씩 기다리지 않음) |
| 모델 배포를 API 배포와 독립적으로 | 실패하면 **배치 순서 그대로** 응답 (재랭킹은 "더 좋게"일 뿐 필수가 아님) |

- **버전 일관성**: recommend-api는 자기가 서빙 중인 `modelVersion`을 요청에 실어 보냅니다. model-server는 그 버전의 벡터를 로드합니다 (`model_store.py`, 최근 2개 버전 LRU).
  그래서 "후보는 v2, 재랭킹 벡터는 v1" 같은 불일치가 생기지 않고, 롤백해도 그대로 맞춰집니다. 파일이 없는 버전이면 CURRENT로 대신하고 `versionMismatch=true`로 알립니다.
- **핫 리로드**: 백그라운드 스레드가 5초마다 `data/models/CURRENT`를 확인해 바뀌면 미리 로드합니다. 깨진 파일이 오면 기존 버전을 유지합니다.
- **응답을 믿지 않기**: 모델 서버가 후보에 없던 상품을 끼워 넣으면(버그, 버전 불일치) recommend-api는 응답 전체를 버립니다 (`ModelServerClient.merge`).
- **실험 오염 방지**: control(인기도) 그룹은 재랭킹하지 않습니다 (`rerank.reason=CONTROL_GROUP`).
- 실무에서는 Triton, TorchServe, BentoML 같은 서빙 프레임워크, GPU 배칭, 피처스토어 온라인 조회가 붙습니다. 원칙(타임아웃, fallback, 버전 일치)은 같습니다.

---

## 14. Redis: 왜 로컬 캐시만으로 부족한가 (2단계)

`recommend-api/.../realtime/RedisRealtimeStore.java`, `InMemoryRealtimeStore.java`, `RealtimeConfig.java`

| 문제 | 로컬 캐시(Caffeine)만 쓰면 | Redis로 |
|---|---|---|
| 서버 10대, 유저의 클릭은 그중 1대로 들어감 | 다음 요청이 다른 서버로 가면 그 클릭을 모름 | 모든 서버가 같은 `recent:{user}`를 봄 → **실시간 피처** |
| "같은 상품 하루 3회까지만 노출" | 서버마다 따로 세서 최대 30회까지 나감 | `freq:{날짜}:{user}` 해시 하나로 공유 → **노출 빈도 제한** |
| 배포·재시작 직후 캐시가 비어 DB로 요청이 몰림 (cold cache) | 서버마다 처음부터 다시 채움 | **L2 캐시** `cand:{버전}:{알고리즘}:{user}` (L1 → L2 → DB) |

- 키 설계: 유저 하나당 키 하나(HGETALL 한 번에 읽기), **모든 키에 TTL** (TTL 없는 키는 결국 메모리를 다 먹습니다), L2 키에 모델 버전을 넣어 버전이 바뀌면 자연히 미스가 나게 합니다.
- **fail-open**: Redis 명령 타임아웃은 200ms이고 서킷브레이커 `redis`로 감쌉니다. 실패하면 그 기능만 생략하고 추천은 나갑니다.
- **로컬 실행**: `recsys.redis.embedded=true`면 recommend-api가 내장 Redis(실제 `redis-server` 바이너리가 든 라이브러리)를 6379에 띄웁니다. Docker나 설치 없이 진짜 Redis로 돌려 보기 위한 학습용입니다. `recsys.redis.enabled=false`면 같은 인터페이스를 메모리로 구현한 버전을 씁니다 (서버 1대에서만 의미가 같습니다).
- 실무에서 더 볼 것: Redis Cluster/Sentinel(고가용성), 핫 키, 캐시 스탬피드(같은 키가 동시에 만료되면 DB 폭주 → 만료 시각에 지터, 잠금), `maxmemory-policy allkeys-lru`.

---

## 15. Airflow: 배치를 "운영" 하기 (2단계)

`airflow/dags/recommendation_pipeline.py`

```
wait_for_logs ─▶ ingest ─▶ transform ─▶ train ─▶ evaluate ─▶ publish ─▶ notify_success
```
| 개념 | 이 DAG에서 |
|---|---|
| 스케줄 | 매일 04:00 KST (전날 로그가 다 모인 뒤, 트래픽 적은 시간) |
| 의존성 | `>>`. 앞이 실패하면 뒤는 안 돌고, 이전 모델이 계속 서빙된다 |
| 재시도 | 기본 2회(지수 백오프). **publish는 0회**: 품질 게이트 실패(종료 코드 3)는 다시 돌려도 같다 → 바로 알림 |
| 실패 알림 | `on_failure_callback` 자리 (Slack/PagerDuty) |
| 센서 | 로그 파일 도착 대기 (`FileSensor`, reschedule 모드로 워커 점유 안 함) |
| 백필 | `catchup=False`. 과거 날짜는 `airflow dags backfill`로 명시적으로. transform이 기준 시각 `--pipeline.transform.as-of={{ data_interval_end }}`를 받으므로 백필해도 그날 기준의 분할·피처로 다시 만들어진다 (3단계 구현). 남은 과제: ingest가 기준일까지의 파일만 읽게 하기 (#14) |
| 동시 실행 | `max_active_runs=1` (버전 전환 충돌, DuckDB 단일 쓰기) |
| 멱등성 | 재시도·백필이 안전하려면 같은 입력으로 두 번 돌려도 결과가 같아야 한다 |

Snowflake 환경에서는 ingest가 `CopyFromExternalStageToSnowflakeOperator`(또는 Snowpipe + 센서)로, transform이 `SQLExecuteQueryOperator(conn_id="snowflake_default")`로, 학습이 `KubernetesPodOperator`/`EcsRunTaskOperator`로 바뀝니다 (DAG 주석 참고).

### 15.1 Grafana 대시보드 — `ops/grafana/dashboards/recsys-overview.json`
요청 수(그룹별), p95/p99 지연, fallback 비율과 사유, 모델 서버 에러율과 호출 결과, 모델 서버 지연(클라이언트 vs 서버), L1/L2 캐시 적중률, 서킷 상태, Redis 오류, 운영 설정 갱신 결과.
알람 후보: fallback 비율 급증, p99 > SLO, 모델 서버 에러율 > 5%, 서킷 OPEN 지속, 설정 갱신 error 연속.

---

## 16. 2단계 개념 → 파일 매핑

| 개념 | 파일 |
|---|---|
| 운영 콘솔 도메인 (슬롯/캠페인/실험/모델/감사) | `admin-console/src/main/kotlin/com/example/recsys/admin/**` |
| 운영 콘솔 스키마·시드 | `db/admin-schema.sql`, `db/admin-seed.sql` |
| MyBatis 동적 검색·통계 | `admin-console/src/main/resources/mapper/*.xml` |
| 낙관적 락, 일관된 에러 | `admin-console/.../common/Errors.kt`, `GlobalExceptionHandler.kt` |
| 서빙 설정 스냅샷 + ETag | `admin-console/.../internal/ServingConfig.kt` ↔ `recommend-api/.../config/ServingConfigHolder.java` |
| 캠페인 적용 규칙 | `recommend-api/.../service/CampaignRules.java` (+ `CampaignRulesTest`) |
| 유저 상태(레벨·등급) | `db/serving-schema.sql`의 `user_profile`, `PublishStage` (적재) |
| 모델 파일 내보내기·버전 승격 | `pipeline/.../support/ModelFiles.java`, `TrainStage`, `PublishStage`, `ServingModelRegistry` |
| 실시간 재랭킹 | `model-server/app/rerank.py`, `app/model_store.py`, `app/main.py` |
| 모델 서버 호출·타임아웃·서킷·fallback | `recommend-api/.../service/ModelServerClient.java` |
| Redis 실시간 피처·L2·빈도 제한 | `recommend-api/.../realtime/*` (+ `RedisRealtimeStoreTest`) |
| 배치 스케줄링 | `airflow/dags/recommendation_pipeline.py` |
| 모니터링 | `ops/prometheus/prometheus.yml`, `ops/grafana/**` |
| 로컬 인프라 | `docker-compose.yml` |

---

## 17. 다음에 공부할 것 (추천 순서)

1. **이 프로젝트 다시 읽기**: `RecommendationService.recommend` → `CandidatePostProcessor` → `PublishStage.run` 순서로 따라가며 각 줄이 "왜" 있는지 설명해 보기
2. **Snowflake 기초**: Stage, `COPY INTO`, Task/Stream, Warehouse 크기와 비용, Time Travel. 이 프로젝트의 `ingest.sql`/`transform_*.sql`을 Snowflake 문법으로 옮겨 보기
3. **Airflow**: DAG, Operator, 재시도, 백필. 이 파이프라인 6단계를 DAG로 그려 보기
4. **추천 모델**: implicit ALS (Hu, Koren, Volinsky 2008), BPR (Rendle 2009), Two-Tower(검색) + GBDT/DNN(랭킹) 2단 구조, YouTube DNN 논문 (Covington 2016)
5. **평가와 실험**: 오프라인 지표 한계, A/B 검정(표본 크기, p-value, CUPED), 인터리빙
6. **서빙 엔지니어링**: Redis 캐시 전략, Kafka, 피처스토어(Feast 문서), ANN(FAISS)
7. **책**: *Practical Recommender Systems* (Kim Falk), Google *Recommendation Systems* 강좌(developers.google.com/machine-learning/recommendation), *Designing Machine Learning Systems* (Chip Huyen)

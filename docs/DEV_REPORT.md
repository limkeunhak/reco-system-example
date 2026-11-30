# 개발 보고서 (1단계)

- 명세: `docs/TASK.md`
- 작업일: 2026-11-30
- 환경: WSL2 (Linux 6.18, x86_64, 8코어/15GB), Docker·시스템 Java 없음
- 결과: 명세의 필수 항목 전부와 선택 항목(행렬분해)을 구현했습니다. `./gradlew build` 통과(테스트 29개), 파이프라인 전체 실행, API 기동, curl 검증까지 끝냈습니다.

---

## 1. 만든 것

### 1.1 환경
| 항목 | 내용 |
|---|---|
| JDK | Eclipse Temurin **21.0.13.1** tarball → `~/.local/jdk/jdk-21.0.13.1+2`, 심볼릭 링크 `~/.local/jdk/current` (sudo 없음). 설치 방법은 README 1장 |
| 빌드 | Gradle Wrapper 8.14.3 (Kotlin DSL), 멀티모듈 `pipeline`, `recommend-api` |
| 프레임워크 | Spring Boot 3.5.16, Resilience4j 2.3.0, Caffeine, Micrometer Prometheus |
| 서빙 DB | H2 2.3 파일 DB (`MODE=MySQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE`). MySQL용 `application-mysql.yml` 두 개 + `docker-compose.yml`(mysql:8.4) |
| 웨어하우스 | DuckDB JDBC 1.5.6.0 (`data/warehouse/warehouse.duckdb`) |
| git | `git init`만 했습니다. 커밋과 push는 하지 않았습니다 |

### 1.2 `pipeline` — 배치 CLI (`--args='<단계...>'`)
| 단계 | 구현 | 핵심 파일 |
|---|---|---|
| generate | 유저 2,000 / 상품 300(6개 카테고리 × 12개 테마) / 이벤트 약 20만 건, 90일, 일자별 CSV. 숨은 패턴: 선호 카테고리 2개 + 선호 테마 2개 + 상품 품질. 신상품 15%, 판매 종료 8%, 신규 가입 6%. 지저분한 로그(중복 0.5%, 없는 상품 0.1%, 대문자 타입 0.1%)도 섞음 | `stage/GenerateStage.java` |
| ingest | `read_csv`/`read_json` glob → `raw.*` (Stage + COPY INTO 역할). API 수집 JSONL도 합침 | `sql/ingest.sql`, `sql/ingest_api_events.sql` |
| transform | 중복 제거(`QUALIFY`), 정규화, 참조 무결성 → `stg.events`. 마지막 14일 기준 시간 분할. implicit 점수(클릭 1, 구매 5, 30일 감쇠), 인기도(스무딩 CTR, 7일 감쇠), 보유 상품, 정답. **평가용(train 기간)과 서빙용(전체 기간)** 두 벌 | `sql/transform_clean.sql`, `sql/transform_features.sql` |
| train | 인기도 / Item-CF(코사인 + shrinkage) / **BPR 행렬분해(SGD, Java 직접 구현)**. eval·serve 두 번 학습, Appender로 적재 | `model/*.java`, `stage/TrainStage.java` |
| evaluate | P@10, R@10, NDCG@10, HitRate@10, Coverage. 모델 4개(random 포함) × 세그먼트(all/warm/cold). 콘솔 표 + `data/reports/evaluation.md/json` + `model.eval_result` | `eval/RankingMetrics.java`, `stage/EvaluateStage.java` |
| publish | 버전 `vyyyyMMdd-HHmmss`로 적재(STAGED) → 검증 5종(건수 정합성, 인기 목록 최소 개수, 유저 커버리지, 참조 무결성, NDCG 게이트 + 베이스라인 비교) → 통과하면 트랜잭션으로 `active_model_version` 전환. 실패하면 FAILED로 표시하고 종료 코드 3. 오래된 버전 정리 | `stage/PublishStage.java`, `support/ServingModelRegistry.java` |
| rollback | 직전 버전으로 포인터 복귀 (명세 외 추가) | `stage/RollbackStage.java` |

### 1.3 `recommend-api` — 서빙
| 명세 항목 | 구현 |
|---|---|
| `GET /v1/recommendations` | items, modelVersion, experiment(name/group/algorithm/bucket), requestId, fallback, fallbackReason, servedAt |
| `GET /v1/items/{id}/similar` | Item-CF 유사도. 없으면 같은 카테고리 인기 상품으로 채움. 없는 상품은 404 |
| `POST /v1/events` | 검증 → `data/raw/api-events/events-YYYY-MM-DD.jsonl` → 다음 ingest 입력. 1회성 상품 구매는 `user_owned_item`에 즉시 반영하고 캐시 무효화 |
| 서빙 단계 | 후보 조회(캐시 → 서킷 → DB) → 필터(미존재/판매중지/보유 1회성/지면 정책) → 다양성(카테고리당 3개) → 인기도로 부족분 채우기 — `CandidatePostProcessor` (순수 함수) |
| 안정성 | Caffeine(키에 버전 포함), JDBC 쿼리 타임아웃 1초, Hikari 커넥션 획득 1초, Resilience4j 서킷(실패율·느린 호출), 메모리 보관 인기 목록(last-known-good), 보유 상품 조회는 fail-open, Bean Validation, 일관된 `ApiError` |
| A/B | `MD5(salt:userId) mod 100`, control=popularity(0–49) / treatment=item_cf(50–99), 설정 오류 시 기동 실패 |
| 핫스왑 | 5초 폴링 → 새 버전 인기 목록을 먼저 로드해 검증 → AtomicReference 교체 → 캐시 비움 |
| 운영 | Actuator(health/liveness/readiness, metrics, prometheus, circuitbreakers), 커스텀 메트릭 `recsys_recommendations_total{group,algorithm,fallback,reason,...}`, `recsys_recommendation_latency_seconds`(히스토그램), `recsys_events_total`, `recsys_model_swaps_total`, 캐시 메트릭. 구조화 로그(파일: logstash JSON, requestId MDC + key-value) |
| `/admin` | `GET model`, `POST model/refresh`, `GET cache`, `POST cache/invalidate`, `GET stats`, `GET experiment?userId=`, `POST chaos` (장애 주입, 실습용) |
| health | `recommendationModel` 지표: 모델이 없으면 OUT_OF_SERVICE이고 readiness 그룹에 포함 (liveness에는 넣지 않음) |

### 1.4 문서
`README.md`(설치·실행·구조도·curl), `docs/LEARNING.md`(개념 12장 + 개념→파일 매핑 + Snowflake/Airflow/피처스토어/실시간/대규모 서빙 비교 + 다음 공부), `docs/EXERCISES.md`(과제 8개), `scripts/demo-curl.sh`(시나리오 12개 데모).

코드는 Java/SQL/YAML/Gradle 합쳐 약 4,200줄이고, "왜 이렇게 하는지"를 한국어 주석으로 달았습니다.

---

## 2. 검증 결과

### 2.1 빌드·테스트 — `./gradlew build` → BUILD SUCCESSFUL

| 모듈 | 테스트 클래스 | 개수 | 결과 |
|---|---|---:|---|
| pipeline | `RankingMetricsTest` (손으로 계산한 P/R/NDCG/HitRate/Coverage, 경계 조건) | 5 | 통과 |
| pipeline | `ModelsTest` (인기도 판매중지 제외, CF 공동소비·대칭·shrinkage·필터·cold, BPR 그룹 선호 학습, TopK 동점 처리) | 6 | 통과 |
| recommend-api | `ExperimentAssignerTest` (결정성, 버킷 균등성 10만 명, salt 독립성, 설정 fail-fast) | 4 | 통과 |
| recommend-api | `CandidatePostProcessorTest` (필터 4종, fallback 채우기와 중복 방지, 다양성 상한과 완화, 지면 정책, 빈 입력) | 5 | 통과 |
| recommend-api | `RecommendApiIntegrationTest` (@SpringBootTest + H2 인메모리 + MockMvc): treatment 개인화와 필터, control 인기도, cold-start, 에러 형식 5종, 연관 상품과 404, 구매 이벤트 즉시 필터와 파일 기록, 핫스왑과 빈 버전 전환 거부, 서킷 OPEN 중에도 응답, actuator와 prometheus와 admin | 9 | 통과 |
| **합계** | | **29** | **실패 0** |

### 2.2 파이프라인 전체 실행 — `./gradlew :pipeline:bootRun --args='all'`

```
✔ [generate]  843 ms  users=2000 items=300 events=202171 (impression=152640 click=36944 purchase=12587) files=90 기간=2026-09-01~2026-11-30
✔ [ingest]    748 ms  raw.users=2000 raw.items=300 raw.events=202171 (그중 API 수집 0건)
✔ [transform] 588 ms  stg.events=200967 (raw 대비 1204건 정제) | 분할점=2026-11-15 23:56:41 train=166450 test=34517 | interaction=23462(full 27565) ground_truth=5774
✔ [train]    1911 ms  eval{popular=100 similarity=5565 candidates=179100} serve{popular=100 similarity=5882 candidates=193200}
✔ [evaluate]  254 ms  평가 유저 1358명 (warm 1217), best NDCG@10 = bpr_mf 0.2191
  검증: coverage=1.000 ndcg={random=0.0230, popularity=0.0959, item_cf=0.1943, bpr_mf=0.2191} → 통과
✔ [publish]  5975 ms  새 활성 버전=v20261130-112027 (이전=null)
■ 파이프라인 종료: 6 단계, 총 10324 ms
```
`java -jar`로 직접 실행하면 Gradle 기동 시간이 빠져 총 5.7~6.4초입니다. 정제된 1,204건은 중복 전송, 없는 상품, 대문자 타입을 걸러낸 것입니다(대문자 타입은 소문자로 바꿔 살림).

**재현성**: 같은 설정으로 두 번 실행하면 지표가 소수점 넷째 자리까지 같습니다. 처음에는 BPR 결과가 실행마다 미세하게 달랐습니다. DuckDB가 병렬로 읽어서 `ORDER BY` 없는 쿼리의 행 순서가 바뀌고, 그 순서가 SGD에 영향을 줬기 때문입니다. 학습 데이터 로딩 쿼리에 `ORDER BY`를 넣어 고쳤습니다 (`TrainingDataLoader`).

### 2.3 오프라인 평가 (K=10, test = 마지막 14일의 클릭·구매)

**segment = all (1,358명)**

| model | Precision@10 | Recall@10 | NDCG@10 | HitRate@10 | Coverage |
|---|---:|---:|---:|---:|---:|
| random | 0.0138 | 0.0328 | 0.0230 | 0.1303 | 1.000 |
| popularity | 0.0554 | 0.1275 | 0.0959 | 0.3932 | 0.043 |
| item_cf | 0.1069 | 0.2439 | 0.1943 | 0.6046 | 0.763 |
| bpr_mf | **0.1134** | **0.2667** | **0.2191** | **0.6377** | 0.806 |

**segment = warm (학습 이력 있음, 1,217명)**

| model | Precision@10 | Recall@10 | NDCG@10 | HitRate@10 | Coverage |
|---|---:|---:|---:|---:|---:|
| random | 0.0139 | 0.0322 | 0.0225 | 0.1323 | 1.000 |
| popularity | 0.0563 | 0.1283 | 0.0973 | 0.3993 | 0.043 |
| item_cf | 0.1138 | 0.2580 | 0.2071 | 0.6352 | 0.763 |
| bpr_mf | 0.1210 | 0.2835 | 0.2348 | 0.6721 | 0.806 |

**segment = cold (학습 이력 없음, 141명)** — 모든 개인화 모델이 인기도 fallback으로 채워지므로 popularity와 값이 같은 것이 정상입니다.

| model | Precision@10 | Recall@10 | NDCG@10 | HitRate@10 | Coverage |
|---|---:|---:|---:|---:|---:|
| random | 0.0128 | 0.0378 | 0.0273 | 0.1135 | 0.993 |
| popularity / item_cf / bpr_mf | 0.0475 | 0.1214 | 0.0834 | 0.3404 | 0.036 |

해석: 개인화 모델이 인기도보다 NDCG가 약 2.0~2.3배 높고, Coverage도 0.04에서 0.76~0.81로 크게 넓습니다. 합성 데이터에 넣은 "카테고리/테마 선호" 패턴을 모델이 실제로 학습했다는 뜻입니다. 연관 상품 결과를 보면 같은 테마(예: "눈꽃") 상품끼리 묶였습니다.

### 2.4 API curl 검증 (`./scripts/demo-curl.sh`, 실제 출력에서 발췌)

```
== 1. 개인화 추천 (userId=1)
  version=v20261130-111506 group=treatment algo=item_cf fallback=False reason=None
   -   98 눈꽃 코스튬 020   COSTUME     41200  score=2.8578  [item_cf]
   -  126 눈꽃 코스튬 027   COSTUME     37300  score=2.8088  [item_cf]
   -   83 눈꽃 펫 017       PET         25600  score=2.1800  [item_cf]
   -  102 눈꽃 탈것 013     MOUNT       38300  score=1.9812  [item_cf]
   -   76 눈꽃 코스튬 015   COSTUME     41700  score=1.9265  [item_cf]
   -  127 암흑기사 탈것 016 MOUNT       52300  score=1.6773  [item_cf]
   ... (10개, 카테고리당 최대 3개: COSTUME 3 / MOUNT 3 / PET 2 / CONSUMABLE 1 / PACKAGE 1)
== 2. control 그룹 유저 (userId=2)       group=control algo=popularity fallback=False
== 3. 신규 유저 cold-start (userId=999991) group=treatment fallback=True reason=NO_CANDIDATES  (전부 [popularity])
== 4. 소모품 상점 지면 (userId=4)        WEAPON_ENHANCE/CONSUMABLE 만 5개 [item_cf]
== 5. 연관 상품 (itemId=98)              126 눈꽃 코스튬 027, 62 눈꽃 코스튬 011, 106 눈꽃 코스튬 023 ... [similar]
== 6. 이벤트 수집 (구매)                 {"eventId":"a281df7a...","accepted":true}   (HTTP 202)
== 7. 구매 후 다시 추천                   98 이 즉시 빠지고 126, 83, 102, 76, 106
```

전체 응답 JSON 한 건 (userId=1, 일부 생략):

```json
{
  "requestId": "9c455881-fd9a-4b00-9280-0ec5e94389ff",
  "userId": 1,
  "slot": "shop_main",
  "modelVersion": "v20261130-110654",
  "experiment": {"experiment": "rec-algo-v1", "group": "treatment", "algorithm": "item_cf", "bucket": 86},
  "fallback": false,
  "items": [
    {"itemId": 98, "name": "눈꽃 코스튬 020", "category": "COSTUME", "price": 41200, "score": 2.857842686490714, "source": "item_cf"},
    {"itemId": 126, "name": "눈꽃 코스튬 027", "category": "COSTUME", "price": 37300, "score": 2.808752681356128, "source": "item_cf"}
  ],
  "servedAt": "2026-11-30T02:07:15.894954834Z"
}
```

에러 응답 (모두 같은 형식, 실제 확인한 것):

| 요청 | HTTP | code |
|---|---|---|
| `userId=0` | 400 | `INVALID_ARGUMENT` (details: `userId: must be greater than 0`) |
| `size=500` | 400 | `INVALID_ARGUMENT` |
| `userId=abc` / userId 누락 | 400 | `INVALID_ARGUMENT` (형식 오류 / 필수 파라미터 누락) |
| `slot=nope` | 400 | `UNKNOWN_SLOT` |
| `/v1/items/77777/similar` | 404 | `ITEM_NOT_FOUND` |
| 이벤트 `eventType=like` / 없는 상품 / 깨진 JSON | 400 | `INVALID_ARGUMENT` / `UNKNOWN_ITEM` / `INVALID_ARGUMENT` |
| 없는 경로 + `X-Request-Id: my-trace-123` | 404 | `NOT_FOUND`, 응답 requestId=`my-trace-123` (전달받은 ID를 이어 씀) |

```json
{"code":"INVALID_ARGUMENT","message":"요청 파라미터가 올바르지 않습니다","requestId":"5e9ea850-...","timestamp":"2026-11-30T02:15:20.252Z","details":["userId: must be greater than 0"]}
```

### 2.5 운영 시나리오 검증

| 시나리오 | 결과 |
|---|---|
| **핫스왑 + 피드백 루프** (API 실행 중에 `ingest transform train evaluate publish`) | ingest `그중 API 수집 1건` → publish `v…111506 → v…111533` → API 로그 `모델 버전 전환: v20261130-111506 → v20261130-111533` (publish 후 약 1.5초, 재시작 없음) |
| **품질 게이트 실패** (`publish --pipeline.publish.min-ndcg=0.9`) | `✘ [publish] 실패: 검증 실패로 v20261130-111544 은 배포하지 않습니다. 현재 활성 버전 유지 = v20261130-111533 \| 사유: [item_cf NDCG 0.1950 < 기준 0.9000]`, `java -jar` **종료 코드 3**, 버전 목록에 FAILED와 사유가 남음, FAILED 버전 데이터는 즉시 삭제 |
| **롤백** (`rollback`) | `활성 버전 v20261130-111533 → v20261130-111506`, 6초 뒤 API가 v…111506으로 서빙 |
| **버전 정리** (publish 3회 더) | 최종 상태 `111611 ACTIVE / 111605 RETIRED / 111600 RETIRED / 111544 FAILED / 111533 PURGED / 111506 PURGED` |
| **DB 장애** (`/admin/chaos?failureRate=1.0`, 31건 요청) | treatment: `DB_ERROR` 5건 → `CIRCUIT_OPEN` 12건, control 14건 정상. **31건 모두 5개 아이템 응답**. 서킷 `OPEN`, `/actuator/health`는 UP(circuitBreakers=UNKNOWN, 의도한 설정) |
| **복구** (chaos 해제 후 12초) | HALF_OPEN → CLOSED, fallback 없음 |
| **느린 DB** (`latencyMs=400`, slow 기준 300ms) | 느린 호출 비율 80% → 서킷 OPEN → 이후 요청은 DB를 부르지 않아 빨라짐 (31건 평균 214ms, 최대 817ms) |
| **모델 없음** (빈 DB로 기동) | liveness 200, **readiness 503**, 추천 `fallbackReason=NO_ACTIVE_MODEL`, `items=[]` |
| **구조화 로그** | `{"requestId":"940c…","event":"recommendation_served","userId":1,"modelVersion":"v…","experimentGroup":"treatment","algorithm":"item_cf","fallback":false,"itemCount":3,"latencyMs":4.48,…}` |
| **Prometheus** | `recsys_recommendations_total{…fallback="true",group="treatment",reason="NO_CANDIDATES"…}`, `recsys_recommendation_latency_seconds_bucket`, `cache_gets_total{cache="candidates",result="hit"}`, `recsys_model_swaps_total` 노출 확인 |

### 2.6 간단 부하 측정 (참고값)
같은 머신에서 Python 클라이언트로 동시 16개, 4,000건(userId 1~2200 무작위, 존재하지 않는 유저 약 9% 포함):
`throughput=1467 rps, p50=9.1ms, p95=23.0ms, p99=34.8ms, fallback=6.2%`, 후보 캐시 적중률 0.535.
측정한 클라이언트와 서버가 같은 머신이고 JIT 예열도 짧아서 절대값보다는 "구조가 동작한다"는 확인용입니다.

---

## 3. 알려진 한계

**검증하지 못한 것**
1. **MySQL 프로필 미검증**: Docker가 없어 `application-mysql.yml`과 `docker-compose.yml`은 실행해 보지 못했습니다. DDL과 SQL은 MySQL 8 문법에 맞췄고 H2는 MySQL 모드로 돌렸지만, `BOOLEAN`→`TINYINT(1)` 매핑이나 `VALUES()` 함수 deprecation 경고(MySQL 8.0.20+) 같은 차이는 실제 MySQL에서 확인이 필요합니다.
2. **Snowflake SQL 미검증**: `QUALIFY`, `DATEDIFF`, `INTERVAL`, `CREATE OR REPLACE TABLE`은 Snowflake 문법과 맞췄습니다. `read_csv`/`read_json`은 DuckDB 전용이라 Stage + `COPY INTO`로 바꿔야 합니다(주석에 대응 문법을 적어 둠).

**설계상 단순화**
3. **랭킹 모델 없음**: 후보 점수를 그대로 순서로 씁니다. 실무의 "후보 생성 → ML 랭킹" 2단 구조 중 랭킹 단계가 없습니다 (LEARNING 2장, 과제 #8).
4. **오프라인 평가와 서빙의 차이**: 평가에는 API의 카테고리 다양성 재정렬과 지면 정책을 반영하지 않았습니다. 그래서 실제로 서빙되는 목록의 지표는 평가 표와 조금 다를 수 있습니다.
5. **분할점이 API 이벤트에 끌려감**: 분할점이 `MAX(ts) - 14일`이라 API로 "지금" 시각 이벤트가 들어오면 분할점이 그만큼 뒤로 밀립니다 (검증 중 12시간 이동을 관찰). 실무에서는 분할 기준일을 배치 실행일로 고정합니다.
6. **ingest는 매번 전체 재적재**: 멱등하고 단순하지만 데이터가 커지면 느립니다. 실무는 증분 적재(COPY INTO 파일 이력, 파티션)를 씁니다.
7. **API 이벤트 컬럼 일부 유실**: `experiment_group`, `model_version`은 JSONL에는 남지만 `raw.events`에 적재하지 않습니다 (A/B 집계 과제 #5에서 추가하도록 남겨 둠).
8. **이벤트 수집이 동기 파일 쓰기**: 서버 한 대 기준입니다. 여러 대일 때 파일 분산, 디스크 장애 시 유실, 쓰기 지연이 생깁니다 (실무는 Kafka).
9. **장애 주입 지연은 JDBC 타임아웃으로 끊기지 않음**: `ChaosMonkey`가 JDBC 바깥에서 `sleep`하므로 1초 쿼리 타임아웃이 걸리지 않고, 서킷의 slow-call 판정에만 걸립니다. 요청 전체 시간 제한(TimeLimiter/Bulkhead)은 없습니다 (과제 #6).
10. **서킷브레이커 하나를 후보·보유 상품·유사도 조회가 공유**합니다. control 그룹의 보유 상품 조회 실패도 서킷 판단에 들어갑니다.
11. **서버마다 핫스왑 시점이 다름**: 각 인스턴스가 5초마다 따로 폴링해서, 여러 대라면 최대 5초 동안 버전이 섞입니다.
12. **보유 상품 캐시 TTL 30초**: 다른 서버에서 들어온 구매는 최대 30초 늦게 반영됩니다 (같은 서버는 즉시 무효화).
13. **상품 마스터를 메모리에 전부 보관**하고 60초마다 갱신합니다. 판매 중지가 최대 60초 늦게 반영됩니다.
14. **`/admin` 인증 없음** (학습용). `recsys.chaos.enabled`는 mysql 프로필에서만 false입니다.
15. **스키마 마이그레이션 도구 없음**: `CREATE TABLE IF NOT EXISTS`만 있어서 컬럼을 바꿔도 기존 DB에는 반영되지 않습니다. 스키마를 바꾸면 `rm -rf data`를 하거나 Flyway를 도입해야 합니다.
16. **H2 `AUTO_SERVER`로 두 프로세스가 공유**: 로컬 편의를 위한 설정입니다. publish 중 대량 insert가 API 조회와 같은 DB 락을 두고 경쟁할 수 있습니다(검증 중 문제는 없었음).
17. **`./gradlew bootRun`의 종료 코드**: 앱이 3으로 끝나도 Gradle은 1을 반환합니다. 종료 코드로 분기하려면 `java -jar`를 씁니다 (README에 명시).
18. **BPR 학습이 단일 스레드 SGD**: 지금 규모에서는 0.2초지만, 유저가 수백만이면 맞지 않습니다.

---

## 4. 리뷰어가 보면 좋을 곳

- 누수 방지: `transform_features.sql`의 `ref_ts`, `TrainStage`의 eval/serve 이중 학습, `EvaluateStage`가 `feat.user_owned_item`(train 기준)을 쓰는지
- 원자적 전환: `ServingModelRegistry.activate`(FOR UPDATE + 단일 UPDATE), `ActiveModelHolder.refresh`(로드 후 교체)
- fallback 사유 구분이 정확한지: `RecommendationService.recommend`의 `reason` 결정 순서
- 지표 구현: `RankingMetrics`와 테스트의 손 계산 값

---

# 2단계: 실무형 스택으로 확장 (`docs/TASK_PHASE2.md`)

- 작업일: 2026-11-30
- 결과 요약: A~E 전 항목의 코드와 파일을 만들었습니다. **완료 기준을 모두 확인했습니다.**
  - `./gradlew build`: Kotlin 포함 테스트 61개 통과
  - model-server `pytest`: 14개 통과
  - 파이프라인 → model-server → admin-console → recommend-api를 띄우고 curl로 확인: ① 캠페인 pin/block 반영, ② model-server 지연·종료 시에도 배치 결과로 응답
- uv 설치 경위: 세션 권한 정책 때문에 제가 설치하지 못해(원격 스크립트 실행, `~/.local/bin` 복사 모두 거부) 사용자가 직접 설치했습니다. Python 3.13.18은 `uv python install 3.13`으로 설치했습니다.

## 1. 만든 것

### 1.1 바뀐 구조 요약 (ARCHITECTURE.md 갱신용)

```
pipeline ──(train)──▶ data/models/staging/bpr_mf.json ──(publish: 검증 통과 시)──▶ data/models/<버전>/ + CURRENT
   └──(publish)──▶ 서빙 DB: rec_* (버전별) + user_profile(신규) + active_model_version
admin-console (Kotlin, :8081) ──JPA/MyBatis──▶ 서빙 DB: rec_slot, campaign, campaign_item, experiment, experiment_group, audit_log
   │                                             (+ model_version / active_model_version 조회·전환, item 조회)
   └── GET /internal/serving-config (ETag) ◀── 5초 폴링 ── recommend-api (:8080)
model-server (FastAPI, :8090) ◀── POST /v1/rerank (100ms 타임아웃 + 서킷) ── recommend-api
Redis (내장 또는 compose :6379) ◀── 최근 행동 / 노출 빈도 / L2 후보 캐시 ── recommend-api
Airflow DAG: wait_for_logs → ingest → transform → train → evaluate → publish → notify  (java -jar pipeline.jar <단계>)
Prometheus ← recommend-api / admin-console(/actuator/prometheus), model-server(/metrics) → Grafana 대시보드
```

**recommend-api 서빙 순서 (변경 후)**
운영 설정 스냅샷 → 알고리즘 결정(슬롯 전략 또는 실험) → 후보(L1 Caffeine → L2 Redis → 서킷 → DB) → 실시간 재랭킹(model-server, control 그룹 제외) → 캠페인 BOOST → 필터(보유/판매중지/BLOCK/노출 빈도) → 다양성 → 인기도 채우기 → 캠페인 PIN 삽입

**응답에 추가된 필드**: `rerank{applied, reason, modelServerVersion, recentItems}`, `matchedCampaigns`, `configVersion`. 새 fallback 사유로 `SLOT_DISABLED`를 추가했습니다.

### 1.2 A. `admin-console` (Kotlin 2.3.21, Spring Boot 3.5.16)
| 영역 | API | 구현 포인트 |
|---|---|---|
| 슬롯 | `GET/POST /api/slots`, `PUT /api/slots/{id}` | 전략(EXPERIMENT 또는 고정 알고리즘), 노출 개수, 카테고리당 상한, 허용 카테고리, 재랭킹 on/off, 하루 노출 빈도 제한. 시드 4개(shop_main, after_purchase, event_tab, consumable_shop) |
| 캠페인 | `GET /api/campaigns`(검색), `GET/POST/PUT/DELETE /api/campaigns/{id}`, `POST .../enable·disable` | 기간, 대상(레벨·결제 등급), 상품별 PIN/BOOST/BLOCK. 규칙 검증(`CampaignRules`: 기간 역전, 같은 위치 PIN, 한 상품 두 액션, 배수 범위, 없는 슬롯·상품) |
| 실험 | `GET/POST/PUT /api/experiments`, `POST .../start·stop` | 비율 합 100, DRAFT→RUNNING→STOPPED, RUNNING은 하나만, 진행 중 수정 금지(버킷 경계 이동 방지), 비율 → 버킷 구간 변환 |
| 모델 버전 | `GET /api/models`, `GET /api/models/{v}`, `POST /api/models/{v}/activate`, `POST /api/models/rollback` | pipeline 소유 테이블이라 MyBatis만 사용. `FOR UPDATE`로 포인터를 잠그고 전환. FAILED·PURGED 버전, 데이터가 없는 버전은 거부 |
| 감사 로그 | `GET /api/audit-logs` | 모든 변경을 같은 트랜잭션에서 기록 (작업자 = `X-Admin-User` 헤더, 없으면 400) |
| 통계 | `GET /api/stats/slots`, `GET /api/stats/audit-activity` | MyBatis 집계 SQL |
| 서빙 계약 | `GET /internal/serving-config` | 슬롯 + 끝나지 않은 활성 캠페인(fetch join) + RUNNING 실험. 내용 해시 ETag → 304 |

- JPA는 엔티티 CRUD, 연관관계(캠페인↔상품, 실험↔그룹, cascade + orphanRemoval), `@Version`에 씁니다. MyBatis는 동적 검색과 페이지네이션, 집계, 다른 시스템 소유 테이블에 씁니다. 선택 기준은 `AdminConsoleApplication.kt` 주석과 LEARNING 12.2에 있습니다.
- 낙관적 락은 두 층입니다. 요청에 실린 version을 비교하고(`checkVersion`), JPA `@Version`이 동시 커밋을 잡습니다. 둘 다 409 `VERSION_CONFLICT`를 반환합니다.
- 에러 형식은 recommend-api와 같은 `{code, message, timestamp, details}`입니다.
- DB는 서빙 DB(H2)를 공유하고 `mysql` 프로필을 제공합니다. PostgreSQL 프로필은 만들지 않았습니다. 서빙 스키마의 `DATETIME`이 PostgreSQL과 호환되지 않기 때문입니다. PostgreSQL은 compose에서 Airflow 메타 DB로만 씁니다.

### 1.3 B. `model-server` (Python 3.13, FastAPI)
- `POST /v1/rerank`, `GET /v1/model`, `GET /health`(모델이 없으면 503), `POST /admin/reload`, `POST /admin/chaos`(지연·실패 주입), `GET /metrics`(Prometheus)
- 점수: `0.5·batch(min-max) + 0.3·session(최근 행동 벡터 평균과의 코사인, 음수는 0) + 0.2·user(σ(p·q+b))`. 없는 항은 빼고 가중치를 다시 나눕니다. 벡터가 없는 상품에는 다른 후보의 평균을 줍니다 (`app/rerank.py`)
- 모델 파일: pipeline train이 BPR 유저·상품 벡터를 `data/models/staging/bpr_mf.json`(약 620KB)으로 내보내고, publish가 검증을 통과하면 `data/models/<버전>/`로 승격하고 `CURRENT`를 갱신합니다 (`ModelFiles.java`). 오래된 버전 디렉터리는 PURGED 정리 때 같이 지웁니다.
- 핫 리로드: 5초마다 `CURRENT`를 감시합니다. 요청에 `modelVersion`이 오면 그 버전을 로드합니다(LRU 2개). 버전이 없으면 CURRENT로 대신하고 `versionMismatch=true`를 돌려줍니다. 깨진 파일이 오면 기존 버전을 유지합니다 (`app/model_store.py`).
- recommend-api 쪽(`ModelServerClient`): JDK HttpClient(HTTP/1.1), connect·read 타임아웃 100ms, 서킷 `modelServer`(10건 중 50% → 5초 OPEN), 실패하면 배치 순서 그대로 돌려줍니다. 응답에 후보 밖의 상품이 있으면 응답 전체를 버립니다. 메트릭은 `recsys_model_server_calls_total{outcome}`과 지연 타이머입니다.

### 1.4 C. Redis (`recommend-api/.../realtime/`)
| 용도 | 키 | 동작 |
|---|---|---|
| 실시간 피처(최근 행동) | `recent:{user}` LIST | click/purchase 이벤트 → LREM+LPUSH+LTRIM(20)+EXPIRE(24h) → 재랭킹 입력 |
| 노출 빈도 제한 | `freq:{yyyyMMdd}:{user}` HASH | impression 이벤트 → HINCRBY, TTL 2일. 슬롯의 `frequencyCap` 이상이면 제외 |
| 2계층 캐시 | `cand:{version}:{algo}:{user}` | L1 Caffeine 미스 → L2 Redis → DB. TTL 10분, 키에 버전이 있어 전환 시 자연히 미스 |

- **로컬 실행 방식**: Docker와 바이너리 설치 없이 **내장 Redis 라이브러리**(`com.github.codemonstur:embedded-redis:1.4.3`, 실제 redis-server 6.x 바이너리 포함)를 recommend-api가 6379에 띄웁니다 (`recsys.redis.embedded=true`, 기본값). compose의 Redis를 쓰려면 `embedded=false`, Redis 없이 쓰려면 `enabled=false`(메모리 대체 구현 `InMemoryRealtimeStore`, 서버 1대 전제)로 실행합니다.
- 모든 Redis 호출은 명령 타임아웃 200ms + 서킷 `redis`로 감싸고 fail-open으로 처리합니다. Redis health indicator는 껐습니다 (Redis 장애가 health DOWN으로 번지지 않게).
- 왜 로컬 캐시만으로 부족한지는 `RealtimeStore.java` 주석과 LEARNING 14장에 설명했습니다.

### 1.5 D. Airflow / Grafana / compose
- `airflow/dags/recommendation_pipeline.py`: `FileSensor(wait_for_logs)` → ingest → transform → train → evaluate → publish → notify_success. 매일 04:00 KST, `catchup=False`, `max_active_runs=1`, 기본 재시도 2회(지수 백오프)이고 publish는 재시도 0회입니다(품질 게이트 실패는 다시 돌려도 같으므로). `on_failure_callback` 알림 자리, `execution_timeout`을 넣었고, 백필·멱등성과 Snowflake Operator 대응은 주석으로 설명했습니다. `airflow/Dockerfile`은 apache/airflow에 JRE 21을 넣습니다.
- `ops/grafana/dashboards/recsys-overview.json`(12개 패널): 그룹별 요청 수, p95/p99, fallback 비율과 사유, 모델 서버 에러율·결과·지연, L1/L2 적중률, 서킷 OPEN, Redis 오류, 설정 갱신 결과. provisioning(datasource, dashboard)과 `ops/prometheus/prometheus.yml`도 함께 넣었습니다.
- `docker-compose.yml`: mysql, redis(+maxmemory/LRU) 기본, profile로 `monitoring`(prometheus, grafana), `airflow`(postgres, airflow), `model-server`를 띄웁니다.

### 1.6 E. 문서
- `README.md`: 새 구조도와 모듈 표, uv/Python 설치, 실행 순서(파이프라인 → model-server·admin-console → API), 운영 콘솔 curl 예시, compose 사용법, 설정 표, 문제 해결
- `docs/LEARNING.md`: 12장(운영 콘솔, JPA vs MyBatis, Kotlin+Spring 주의점), 13장(모델 서빙 분리), 14장(Redis), 15장(Airflow, Grafana), 16장(2단계 개념→파일 매핑)을 추가하고, 11장 실무 비교표를 갱신했습니다
- `docs/EXERCISES.md`: 실습 9~14번 추가 (카테고리 부스트 정책, 모델 서버 장애 관찰, MyBatis 캠페인 성과 통계, 낙관적 락, Redis 켜고 끄기, Airflow 백필)
- `scripts/demo-phase2.sh`: 완료 기준 ①② 데모
- `docs/ARCHITECTURE.md`, `docs/architecture.html`, `docs/REVIEW_TASK.md`는 **수정하지 않았습니다** (요청대로).

### 1.7 1단계 코드 변경 (최소 범위)
- pipeline: `BprMfModel`에 벡터 getter를 추가했습니다. `TrainStage`는 모델 파일을 내보내고, `PublishStage`는 `user_profile` 적재와 모델 파일 승격을 하고, `ServingModelRegistry`는 CURRENT 갱신과 디렉터리 정리를 합니다. 평가 지표는 1단계와 같습니다(bpr_mf NDCG@10 0.2191).
- recommend-api: `RecommendationService`를 다시 작성했습니다(위 순서). 슬롯 목록과 실험은 운영 설정이 우선하고 `application.yml`은 기본값이 됩니다. `size`를 생략하면 슬롯 기본 개수를 씁니다. `EventService`는 Redis를 갱신합니다. `/admin/serving-config`, `/admin/serving-config/refresh`, `/admin/realtime`를 추가하고 `/admin/stats`에 의존 시스템 상태를 넣었습니다.
- 1단계 통합 테스트는 외부 의존을 끈 설정(`admin-console/model-server/redis.enabled=false`)으로 그대로 통과합니다.

## 2. 검증 결과

### 2.1 `./gradlew build` → BUILD SUCCESSFUL

| 모듈 | 테스트 | 개수 | 결과 |
|---|---|---:|---|
| pipeline | 1단계 그대로 | 11 | 통과 |
| recommend-api | 1단계 18개 + `CampaignRulesTest`(6) + `ModelServerClientMergeTest`(2) + `RedisRealtimeStoreTest`(4, **실제 내장 redis-server 프로세스**) + `Phase2IntegrationTest`(7, admin-console·model-server를 JDK HttpServer 스텁으로 대체) | 37 | 통과 |
| admin-console | `RulesTest`(6, 순수 규칙) + `AdminConsoleIntegrationTest`(7, @SpringBootTest + H2 + MockMvc) | 13 | 통과 |
| **합계 (Gradle)** | | **61** | **실패 0** |
| model-server (pytest) | rerank 5 + model_store 4 + api 5 | 14 | 통과 |

`Phase2IntegrationTest`가 확인하는 것: pin/block 반영과 재시작 없는 설정 갱신, 결제 등급 대상 캠페인, treatment만 재랭킹하고 control은 `CONTROL_GROUP`, 모델 서버 300ms 지연 시 100ms에 끊고 `TIMEOUT`과 배치 순서(요청 전체가 290ms 미만), 500 응답 시 `ERROR`, 연속 실패 후 `CIRCUIT_OPEN`이 되고 모델 서버를 호출하지 않음, 노출 빈도 제한, 꺼진 슬롯(`SLOT_DISABLED`), admin-console이 죽어도 마지막 설정 유지.
`AdminConsoleIntegrationTest`가 확인하는 것: 캠페인 CRUD, MyBatis 검색(상태·상품 역검색·액션별 개수), ETag 304, 낙관적 락 409, 검증 400과 헤더 누락 400, 슬롯 버전 검사, 실험 단일 RUNNING과 진행 중 수정 금지, 모델 롤백과 PURGED 거부, 감사 로그.

### 2.2 model-server 테스트 — `cd model-server && uv run pytest -v` → **14 passed** (Python 3.13.18)

| 파일 | 개수 | 내용 |
|---|---:|---|
| `tests/test_rerank.py` | 5 | 최근 행동과 비슷한 상품이 올라감, 정보가 없으면 배치 순서 유지, 유저 벡터 항, 모르는 상품은 다른 후보 평균, 최근일수록 가중 |
| `tests/test_model_store.py` | 4 | CURRENT 변경 시 핫 리로드, 요청 버전 우선과 없는 버전 fallback, LRU 2개, 깨진 파일이면 기존 버전 유지 |
| `tests/test_api.py` | 5 | 응답 계약, versionMismatch, 422 검증 + health + model + metrics, chaos 실패, 모델이 없을 때 health 503 + 배치 점수만으로 응답 |

uv 설치 전에 시스템 Python 3.14 임시 러너로 순수 로직을 돌리다 공식 문제를 하나 찾아 고쳤습니다. 세션 유사도를 `(cos+1)/2`로 옮기면 무관한 상품도 0.5를 받아 신호가 약해집니다. 그래서 음수는 자르고, 모르는 상품은 다른 후보 평균으로 채우게 바꿨습니다.
uv 설치 후 처음 돌린 pytest에서는 API 테스트 5개가 실패했습니다. 테스트가 `importlib.reload`로 모듈을 다시 읽을 때 Prometheus 메트릭이 전역 레지스트리에 두 번 등록됐기 때문입니다. 테스트를 맞추는 대신 구조를 고쳤습니다. 메트릭을 `app/metrics.py`로 분리하고, 앱 상태를 `create_app()` 팩토리와 `app.state`로 옮겨, 테스트마다 새 앱을 만듭니다.

### 2.3 end-to-end (실행 순서: pipeline all → admin-console → recommend-api, model-server는 처음엔 끄고 나중에 기동)

```
✔ [train]   ... serve{popular=100 similarity=5882 candidates=193200 modelFile=data/models/staging/bpr_mf.json}
  적재 완료 version=v20261130-124423 item=300 owned=4619 profile=2000 popular=100 similarity=5882 candidates=193200
✔ [publish] 새 활성 버전=v20261130-124423
recommend-api 로그: 내장 Redis 시작: localhost:6379 / 실시간 저장소: Redis / 운영 설정 반영: version=aaeb41618d294d52 슬롯 4개, 캠페인 0개
```

**① 캠페인 pin/block 반영** (`POST /api/campaigns` 후 4.5초 만에 반영, 재시작 없음)
```
캠페인 전 (userId=1, treatment, item_cf):  98 126 83 102 76 127
캠페인 후 (config=195c8822245fd454, campaigns=[1]):
   -    5 황금 무기강화석 002   WEAPON_ENHANCE [campaign_pin]   ← 1위 고정
   -  126 눈꽃 코스튬 027       COSTUME        [item_cf]
   -  218 해적 소모품 036       CONSUMABLE     [campaign_pin]   ← 3위 고정
   -   83 눈꽃 펫 017           PET            [item_cf]
   -  102 눈꽃 탈것 013         MOUNT          [item_cf]
   -   76 눈꽃 코스튬 015       COSTUME        [item_cf]        (98 은 BLOCK 으로 사라짐)
control 그룹(userId=2, popularity)에도 같은 캠페인 적용: 5, 153, 218, 29
긴급 중단(POST /api/campaigns/1/disable?version=0) 6초 뒤 → campaigns=[], 원래 목록 복귀
```

**② model-server가 꺼진 상태에서 응답** (treatment 유저 20명)
```
   3 UNAVAILABLE  items=10      ← 연결 거부 감지
  17 CIRCUIT_OPEN items=10      ← 서킷 OPEN, 모델 서버 호출 생략
  평균 24.9 ms, 최대 39.2 ms    (전부 HTTP 200, 10개씩)
recsys_model_server_calls_total{outcome="circuit_open"} 17.0
recsys_model_server_calls_total{outcome="unavailable"} 5.0
/admin/stats dependencies.modelServer = {circuit: OPEN, enabled: true}
```
`scripts/demo-phase2.sh` 출력에서도 8건 모두 200, 6~11ms, `rerank=CIRCUIT_OPEN items=6`이었습니다.

**② model-server를 켠 상태 → 지연 주입 → 프로세스 종료** (`scripts/demo-phase2.sh` + 수동)
```
model-server 시작: current=v20261130-124842 (items=300, users=1932)
기준선 (userId=1, 서빙 버전 v20261130-124423 = admin-console 롤백 후):
  rerank=True  → 98 126 83 29 102 15
  (배치 순서는 98 126 83 102 76 127. 최근 클릭한 29(사이버 소모품) 쪽으로 재정렬됨)
model-server loadedVersions = ['v20261130-124423', 'v20261130-124842']
  ← CURRENT(842)와 다른 서빙 버전(423)을 요청에 실어 보내 그 자리에서 로드 (버전 일치)
캠페인 + 재랭킹 동시 적용: 5[pin] 126 218[pin] 83 29 102  (rerank=True, campaigns=[4])
지연 300ms 주입 (타임아웃 100ms):
  요청 1: 200 0.117s rerank=TIMEOUT       items=6
  요청 2: 200 0.116s rerank=TIMEOUT       items=6
  요청 3~8: 200 0.006~0.008s rerank=CIRCUIT_OPEN items=6
chaos 해제 6초 후: HALF_OPEN → 재랭킹 성공 (outcome="success" 카운터 증가)
model-server 프로세스 kill:
  200 0.012s rerank=False/UNAVAILABLE items=6 top=[98, 126, 83, 102, 76, 127]   ← 배치 순서로 복귀
  200 0.010s rerank=False/UNAVAILABLE ...
  200 0.006s rerank=False/CIRCUIT_OPEN ... (이후 5건 동일)
recsys_model_server_calls_total: circuit_open=72, success=6, timeout=4, unavailable=19 (세션 누적)
```

**Redis**
```
after_purchase 슬롯(item_cf 고정, 하루 3회 제한): [98, 126, 83, 102, 127, 29]
126 impression 3회 후:                              [98, 83, 102, 76, 127, 29]   ← 126 제외
GET /admin/realtime?userId=1 → {"todayImpressions":{"126":3},"recentItems":[29,83],"backend":"redis"}
L1 을 비운 뒤 재요청 → recsys_l2cache_total{result="hit"} 1.0
```

**모델 버전 (admin-console)**
```
pipeline 재실행(API 수집 5건 반영) → v20261130-124842 활성 → recommend-api 자동 전환
POST /api/models/rollback (bob) → {"version":"v20261130-124423","previousVersion":"v20261130-124842"} → 6초 뒤 recommend-api 서빙 버전 v20261130-124423
감사 로그: alice CREATE CAMPAIGN 1 / bob ACTIVATE MODEL_VERSION v20261130-124423 / alice DISABLE CAMPAIGN 1
```

**검증 오류 응답 예**
```json
{"code":"INVALID_CAMPAIGN","message":"캠페인 규칙 위반: endAt 은 startAt 보다 뒤여야 합니다 / PIN 상품 99999: pinPosition 은 1~50 / 없는 상품: [99999]"}
{"code":"VERSION_CONFLICT","message":"캠페인 1 이(가) 다른 사용자에 의해 수정되었습니다 (요청 version=7, 현재 version=0). 새로 조회 후 다시 시도하세요"}
{"code":"INVALID_ARGUMENT","message":"필수 헤더 누락: X-Admin-User (변경 작업은 X-Admin-User 헤더로 작업자를 밝혀야 합니다)"}
```

**Grafana 패널이 쓰는 메트릭이 실제 노출되는지**: `recsys_recommendations_total`, `recsys_recommendation_latency_seconds_bucket`, `recsys_model_server_calls_total`, `recsys_model_server_latency_seconds_sum/count`, `recsys_l2cache_total`, `recsys_serving_config_refresh_total`, `resilience4j_circuitbreaker_state{name=servingDb|modelServer|redis}`, `cache_gets_total`를 `/actuator/prometheus`에서 확인했습니다. `recsys_redis_errors_total`은 오류가 생겨야 나타납니다. Grafana와 Prometheus 자체는 실행하지 못했습니다.

## 3. 알려진 한계 (2단계)

1. **재랭킹 가중치 미튜닝, 성능 미측정**: model-server는 순수 Python으로 50개 후보 × 32차원을 계산합니다. 정상 요청의 서버 처리 시간은 짧지만 부하 테스트는 하지 않았습니다. 후보나 차원이 커지면 numpy나 배치 추론이 필요합니다.
2. **Docker 없음**: compose(MySQL, Redis, PostgreSQL, Airflow, Prometheus, Grafana)는 파일만 있고 실행하지 못했습니다. Airflow DAG는 `py_compile` 문법 검사만 했습니다(Airflow 미설치). Grafana JSON은 JSON 파싱만 확인했습니다.
3. **admin-console에서 모델을 전환해도 `data/models/CURRENT`는 바뀌지 않습니다.** recommend-api가 요청마다 서빙 버전을 보내므로 재랭킹 버전은 맞지만, 그 상태에서 model-server를 재시작하면 기본 버전이 롤백 전 버전입니다 (첫 요청에서 바로 맞춰짐). 운영에선 모델 레지스트리 하나가 포인터를 관리해야 합니다.
4. **admin-console에 인증·권한이 없습니다**: `X-Admin-User` 헤더를 그대로 믿습니다. 실무에선 SSO, 역할(조회/편집/승인), 승인 워크플로가 필요합니다.
5. **PostgreSQL 프로필 없음**: 서빙 스키마의 `DATETIME`·`ON DUPLICATE KEY UPDATE`가 MySQL 문법이라서입니다. PostgreSQL은 Airflow 메타 DB로만 씁니다.
6. **스키마 마이그레이션 도구 없음**: `CREATE TABLE IF NOT EXISTS`라 1단계에서 만든 DB에 새 테이블은 생기지만, 기존 테이블 변경은 반영되지 않습니다. 이번 검증은 `rm -rf data` 후 새로 만든 DB로 했습니다.
7. **서빙 설정 일관성**: 서버마다 각자 5초 폴링이라 캠페인 반영 시점이 서버 간 최대 5초 어긋납니다. 캠페인 시작·종료 시각은 각 서버 시계 기준입니다(NTP 전제).
8. **노출 빈도 제한은 클라이언트가 보낸 impression 이벤트에 의존합니다.** 서버가 "응답했다"를 노출로 세지 않습니다(실제로 화면에 안 보였을 수 있으므로). 이벤트가 유실되면 제한이 느슨해집니다.
9. **재랭킹 효과는 오프라인 평가가 없습니다**: 세션 정보는 오프라인 평가셋에 반영되지 않아, 재랭킹이 좋아졌는지는 온라인 실험으로만 확인할 수 있습니다. 가중치(0.5/0.3/0.2)도 튜닝하지 않았습니다.
10. **캠페인 효과 측정 없음**: `source=campaign_pin`이 응답에 있지만 이벤트에 실려 웨어하우스까지 가지는 않습니다(과제 11).
11. **내장 Redis는 학습용**입니다. 영속화 끔, 단일 노드, recommend-api 프로세스와 생명주기를 같이합니다. 여러 인스턴스를 띄울 때는 하나만 띄우거나 compose Redis를 써야 합니다.
12. 1단계 한계(랭킹 모델 없음, 분할점 이동, 동기 파일 이벤트 수집 등)는 그대로입니다.

## 4. 재현 명령

```bash
./gradlew build                                             # 61 tests
(cd model-server && uv sync && uv run pytest -q)            # 14 passed (uv.lock 포함)
./gradlew :pipeline:bootRun --args='all'
(cd model-server && uv run uvicorn app.main:app --port 8090) &
./gradlew :admin-console:bootRun &
./gradlew :recommend-api:bootRun &
./scripts/demo-phase2.sh                                    # ① 캠페인 반영, ② 재랭킹 → 지연 주입 → TIMEOUT → CIRCUIT_OPEN
```
WSL 주의: PATH에 공백이 든 Windows 경로가 섞여 있으면 `env PATH=$HOME/.local/bin:$PATH ...`처럼 따옴표 없이 넘길 때 깨집니다. `~/.local/bin/uv`를 절대 경로로 쓰거나 `export PATH="$HOME/.local/bin:$PATH"`를 쓰세요.

---

# 3단계: 1단계 리뷰 반영 + sample-shop 연동 + 끝에서 끝까지 확인 (`docs/TASK_FIXES.md`)

- 작업일: 2026-11-30
- 결과 요약: 리뷰(`docs/REVIEW_PHASE1.md`)의 필수 1~4번, 문서 정정, 선택 5~10번을 모두 반영하고 항목마다 회귀 테스트를 붙였습니다. sample-shop을 8070으로 옮기고 recommend-api와 실제로 연동했습니다.
  `rm -rf data`부터 시작해 pipeline → model-server → admin-console → recommend-api → sample-shop → 시뮬레이터 → A/B → pipeline 재실행까지 확인했습니다. 마지막에 서버 5개(8070/8080/8081/8090/내장 Redis 6379)를 모두 종료했습니다.
- E2E 도중 실제 연동 문제를 2개 더 찾아 고쳤습니다: **기동 직후 첫 요청 지연**(워밍업 추가), **이벤트 전달 병목으로 1,983건 유실**(배치 이벤트 API 추가).
- 2단계에서 이미 해결돼 있던 리뷰 항목은 없었습니다. 리뷰 시점(1단계) 문제가 2단계 코드에도 그대로 남아 있었습니다.

## 1. 리뷰 반영

| # | 항목 | 수정 | 회귀 테스트 |
|---|---|---|---|
| 1 | 모델 전환 시 카탈로그 미갱신 | `ActiveModelHolder.refresh()`가 **카탈로그를 먼저 갱신**하고, 실패하거나 비어 있으면 전환하지 않음. readiness(`recommendationModel`)는 카탈로그가 비면 OUT_OF_SERVICE | `RecommendApiIntegrationTest.switchingToVersionWithNewItemRefreshesCatalogFirst` (카탈로그가 모르는 신상품 13이 든 v3로 전환 → 즉시 추천, similar 200), `ModelHealthIndicatorTest` |
| 2 | 다양성 보충이 fallback으로 집계 | 채우기 순서 변경: 개인화(상한) → **개인화(상한 해제)** → 인기(상한) → 인기(해제). 개인화 후보가 충분하면 인기 상품을 섞지 않음. 트레이드오프는 `CandidatePostProcessor` 주석과 LEARNING 2장에 | `CandidatePostProcessorTest.enoughPersonalizedCandidatesNeverPullFallbackForDiversity` |
| 3 | 이벤트 시각 미검증 + MAX(ts) 분할 | API: 서버 시각보다 5분 넘게 미래면 400 `INVALID_TS`(시계 오차 5분 허용). 파이프라인: **배치 기준 시각 `pipeline.transform.as-of`**(기본 = 실행 시각), as-of 이후 이벤트 제외, test = [as-of−14일, as-of). Airflow DAG는 `{{ data_interval_end }}`를 넘김 | `eventTimestampValidationAndAttributionFields`, `PipelineIntegrationTest`(미래 이벤트 제외, cutoff 값) |
| 4 | 신규 유저 이벤트 소실 | `transform_clean.sql`에서 유저 `JOIN` → **`LEFT JOIN`** + `is_new_user` 표시, transform 로그에 "유저 마스터에 없는 신규 유저 N명의 이벤트 M건 포함" | `PipelineIntegrationTest`(마스터에 없는 990001의 이벤트가 피처·서빙 후보·서빙 DB까지) |
| 5 | BPR 음성 샘플링 무한 루프 | 모든 상품과 상호작용한 유저는 학습 쌍에서 제외, 양성 쌍이 0개면 학습 생략 | `ModelsTest.bprTerminatesWhenUserInteractedWithEveryItem` (5초 타임아웃) |
| 6 | 평가에 분할 후 출시 상품 포함 | 평가 경로(`TrainingDataLoader.load("")`, `EvaluateStage`의 판매중 목록)는 `released_at <= cutoff` 상품만. LEARNING 7장에 "마스터 테이블의 시점 누수(SCD)" 설명 | `PipelineIntegrationTest`(분할 후 출시 상품이 있지만 eval 후보에는 0건) |
| 7 | publish 고아 STAGED / 비원자적 rollback | 선행 테이블(eval_result 등) 확인을 STAGED 등록 **전에** 하고 안내 메시지로 종료(코드 3). 적재·검증 중 예외 → FAILED + 행 삭제. cleanup이 남은 STAGED를 FAILED로 정리. rollback은 한 트랜잭션 + `FOR UPDATE` 안에서 확인과 전환 | `PipelineIntegrationTest`(evaluate 없이 publish → 안내, 게이트 실패 → 이전 버전 유지 + FAILED 행 0, 롤백 + CURRENT, 고아 STAGED 정리, 활성·직전 버전 보호) |
| 8 | 보유 상품 조회 실패를 조용히 삼킴 | fail-open은 유지하되 `log.warn` + `recsys_fail_open_total{dependency=owned_items/user_profile/similar_items}` | `circuitBreakerOpensOnDbFailuresAndStillServes`에 메트릭 단언 추가 |
| 9 | 경계값 | `ndcgAtK`/`recallAtK`가 k≤0이면 0(NaN 방지). Item-CF는 score≤0 상호작용 무시 | `RankingMetricsTest.nonPositiveKIsZeroNotNaN`, `ModelsTest.itemCfIgnoresNonPositiveScores` |
| 10 | pipeline 핵심 단계 테스트 부재 | 인메모리 DuckDB + H2로 generate → … → publish ×2 → 게이트 실패 → rollback 전 흐름 통합 테스트 | `PipelineIntegrationTest` (위 3·4·6·7 단언 포함, 테스트 데이터 유저 300 / 상품 60 / 40일) |
| 문서 | LEARNING "9장의 표" → 10장(+16장), 랭킹 과제 #6 → #8, 실험군·모델 버전의 웨어하우스 적재 설명을 실제 코드에 맞춤 | 설명이 아니라 **ingest에 포함**시킴(2장 참고). EXERCISES 5번·14번도 갱신 | `PipelineIntegrationTest`(귀속 컬럼 단언) |
| 문서 | `@Max(50)` 하드코딩, `similar()`에 max-size 미적용 | 두 엔드포인트 모두 `recsys.max-size`로 코드 검사 (애노테이션 상수로는 설정을 쓸 수 없음) | 기존 `invalidRequestsReturnConsistentErrors`(size=51 → 400) |
| 참고 | 인기도 감쇠 상수 7.0, `ctr_smoothed` | `pipeline.transform.popularity-decay-days` 설정으로, `ctr_smoothed`는 용도 주석(학습 미사용, 분석·실습용) | — |

## 2. sample-shop 연동

| 항목 | 수정 |
|---|---|
| 포트 충돌 | sample-shop **8070** (model-server 8090 유지). `application.yml`, `ShopApplication` 주석, sample-shop README, 루트 README 포트 정리 |
| 이벤트 필드 | recommend-api `EventRequest`에 `position`(1~1000), `source`(≤32자) 추가 → JSONL → `ingest_api_events.sql`이 `request_id, model_version, experiment_group, position, source→rec_source`를 `raw.events`에 적재 → `stg.events`까지. 게임 로그 행은 NULL. 기존 `source`(game_log/api) 컬럼과 헷갈리지 않게 카드 출처는 `rec_source`라는 이름 사용 |
| 상품 목록 | sample-shop 기본값을 `../data/raw/items/items.csv`(파이프라인이 만든 현재 목록)로 바꾸고, 파일이 바뀌면 30초마다 다시 읽음(빈 파일이나 깨진 파일이면 이전 목록 유지). 파일이 없으면 빌드 시점 스냅샷. `/api/ops`에 `catalogSource` 노출 |
| 2단계 응답 필드 | `RecDtos`에 `rerank`, `matchedCampaigns`, `configVersion` 추가 → 디버그 패널에 "실시간 재랭킹(적용/이유/model-server 버전)", "적용 캠페인", "운영 설정 버전" 표시. 캠페인 PIN 카드(`source=campaign_pin`)에는 디버그와 상관없이 "📌 기획전 고정" 배지 |
| 신규 유저 | 시뮬레이터에 `newUserShare` 추가(신규 유저 id 980000~, A/B 화면에 입력칸 + 상태에 신규 유저 수). 리뷰 #4 수정과 함께 "신규 유저 행동 → 다음 배치에서 개인화"를 E2E로 확인(3.6) |
| **(E2E에서 발견) 이벤트 유실** | 단건 전송(초당 50건)으로는 시뮬레이터 속도(초당 약 1,700건)를 못 따라가 큐(1만 건)가 넘쳐 **1,983건이 버려짐**. recommend-api에 **`POST /v1/events/batch`**(최대 500건, 건별 부분 성공: 거절된 index와 code 반환) 추가. sample-shop은 200건씩 배치로 보내고, 배치 API가 없는 서버(404)면 단건 전송으로 자동 전환 |
| **(E2E에서 발견) 기동 직후 지연** | recommend-api 첫 요청이 714ms → 479ms → 147ms … (JIT, model-server·Redis·DB 첫 연결). sample-shop 타임아웃(300ms)에 걸려 **배포 직후 첫 유저들이 기본 진열(2차 fallback)을 봄**. recommend-api에 `WarmUp` 추가: ApplicationReadyEvent에서 readiness 전에 추천·연관 경로를 미리 태움 (유저 8명 × 20회 = 160 반복, 반복마다 슬롯 4개 추천 + 연관 1회 → 추천 640회 + 연관 160회. 4단계에서 정정)(`recsys.warm-up.*`) |

테스트 추가: sample-shop `CatalogTest`(2), `ShopServiceTest`(2단계 필드·PIN 1), `EventForwarderTest`(배치 3: 부분 거절, 404 → 단건 전환, 5xx 재시도), `TrafficSimulatorTest`(신규 유저 1). recommend-api `eventBatchAcceptsValidAndReportsRejectedPerItem`.

## 3. 검증 결과

### 3.1 빌드·테스트
| 명령 | 결과 |
|---|---|
| `./gradlew build` | BUILD SUCCESSFUL — pipeline **15** (+4), recommend-api **42** (+5), admin-console **13** = 70개, 실패 0 |
| `cd sample-shop && ./gradlew build` | BUILD SUCCESSFUL — **45**개 (38 → 45), 실패 0 |
| `cd model-server && uv run pytest` | **14 passed** |

### 3.2 끝에서 끝까지 (E2E) — 실행 순서와 핵심 출력

```bash
rm -rf data sample-shop/data            # sample-shop/data = sample-shop 자체 이벤트 기록(A/B 화면). 깨끗한 A/B 를 위해 같이 비움
java -jar pipeline/build/libs/pipeline-0.1.0.jar all
(cd model-server && uv run uvicorn app.main:app --port 8090) &
java -jar admin-console/build/libs/admin-console-0.1.0.jar &
java -jar recommend-api/build/libs/recommend-api-0.1.0.jar &
(cd sample-shop && java -jar build/libs/sample-shop-0.1.0.jar) &     # :8070
```

**① 파이프라인 첫 실행** (as-of = 실행 시각)
```
✔ [generate]  users=2000 items=300 events=202171 ... 기간=2026-09-01~2026-11-30
✔ [ingest]    raw.events=202171 (그중 API 수집 0건)
  기준 시각 as-of=2026-11-30 13:26:09 (test 기간 2026-11-16 13:26:09 ~ as-of), 이후 이벤트 0건 제외 | API 이벤트 0건 | 신규 유저 0명
✔ [evaluate]  평가 유저 1330명, best NDCG@10 = bpr_mf 0.2162   (item_cf 0.1946, popularity 0.0961)
✔ [publish]   새 활성 버전=v20261130-132612
```

**② 서버 기동** (모두 LISTEN: 8090, 6379, 8080, 8081, 8070)
```
recommend-api: 내장 Redis 시작 / 운영 설정 반영 version=aaeb41618d294d52 슬롯 4개 / 모델 버전 전환 null → v20261130-132612
recommend-api: 워밍업 완료: 160회 (1548 ms), 첫 요청 321 ms → 마지막 8 ms
               (4단계 정정: "160회" 는 유저 단위 반복 수. 실제 호출은 추천 640회 + 연관 160회. 로그 문구도 4단계에서 고침)
sample-shop:   상품 마스터 로드: …/data/raw/items/items.csv (300개)
```

**③ sample-shop → recommend-api → model-server** (`GET :8070/api/shop`, 기동 직후 첫 화면)
```
user=1      treatment item_cf  rerank=True             163ms   [(1, 98,'item_cf'), (2,126,'item_cf'), (3,83,'item_cf') …]
user=9      treatment item_cf  rerank=True              19ms
user=990001 control popularity rerank=False/CONTROL_GROUP 8ms  (샘플 상점의 "신규 유저")
```
워밍업 전 같은 시나리오에서는 user=1, 9가 `bff_fallback=TIMEOUT`(355ms, 302ms)으로 기본 진열을 봤습니다.

**④ admin-console 캠페인 → sample-shop 화면** (2위 = 218 PIN, 98 BLOCK, 재시작 없이 6초 안에 반영)
```
user=1 campaigns=[1]  [(1,126,'item_cf'), (2,218,'campaign_pin'), (3,83,'item_cf') …]   ← 98 사라지고 218 이 2위
user=9 campaigns=[1]  [(1,153,'item_cf'), (2,218,'campaign_pin'), (3,52,'item_cf') …]
```

**⑤ 시뮬레이터** `POST :8070/api/simulate {"users":400,"sessionsPerUser":3,"consumableShare":0.2,"seed":1,"newUserShare":0.15}`
```
sessions=1200 impressions=12000 clicks=915 purchases=243 bffFallbackSessions=0 newUsers=72   (약 8초)
forwarder: enqueued=13158 sent=13158 failedAttempts=0 dropped=0      ← 배치 API 도입 후 (도입 전: sent 3809, dropped 1983)
data/raw/api-events/events-2026-11-30.jsonl: 13158줄
```
시뮬레이션 전 신규 유저(980002~ treatment)는 `NO_CANDIDATES`였습니다.

**⑥ A/B 결과** (sample-shop `GET /api/ab-stats?traffic=simulated`)
| 그룹 | 노출 | 클릭 | 구매 | CTR | CVR |
|---|---:|---:|---:|---:|---:|
| control (popularity) | 6,180 | 407 | 97 | 6.59% | 23.8% |
| treatment (item_cf) | 5,820 | 508 | 146 | 8.73% | 28.7% |

`ctrLift = +32.5%, z = 4.42`. 카드 source별 CTR: campaign_pin 10.8%, item_cf 9.0%, popularity 6.3%.
(시뮬레이터의 클릭 모델이 "선호 카테고리 4배 + 위치 감쇠"라서 개인화가 유리하게 나오는 것은 설계상 당연합니다. 실제 서비스의 효과 크기가 아닙니다.)

**⑦ 파이프라인 재실행** (API는 켠 채) `java -jar pipeline.jar ingest transform train evaluate publish`
```
✔ [ingest]    raw.events=215329 (그중 API 수집 13158건)
  기준 시각 as-of=2026-11-30 13:27:33 … | API 이벤트 13158건 (실험군 귀속 13158건) | 유저 마스터에 없는 신규 유저 72명의 이벤트 2344건 포함
✔ [train]     serve{… candidates=200200}           (첫 실행 193200 → +7,000행 = 70명 × 2 알고리즘 × 50.
               그중 60명은 아래 ⑧의 신규 유저. 나머지 10명은 이전에 학습 이력이 없던 합성 유저가 시뮬레이터로 처음 행동한 것으로 보이나 직접 확인하지 않음)
✔ [publish]   새 활성 버전=v20261130-132736 (이전=v20261130-132612)
recommend-api: 13:27:41 모델 버전 전환: v20261130-132612 → v20261130-132736   (publish 약 5초 뒤, 재시작 없음)
model-server:  current=v20261130-132736, loaded=[…132612, …132736], users 1932 → 2002
```

**⑧ 신규 유저가 학습 데이터에 들어갔고 개인화됐는가**
```
신규 유저 72명 중 클릭/구매한 60명 → feat.user_item_interaction_full 60명, model.user_candidates_serve 60명
GET /v1/recommendations?userId=980009 → v20261130-132736 treatment fallback=None rerank=True [item_cf, campaign_pin, item_cf, item_cf, item_cf]
(980029, 980039, 980043, 980052 동일. control 신규 유저 980007/980021 은 의도대로 popularity)
```

**⑨ 웨어하우스 SQL로 다시 확인** (DuckDB, `uv run --with duckdb`로 읽기 전용 접속)
```
stg.events 출처별 (source, 건수, experiment_group, position, rec_source 채워진 건수)
  ('api', 13158, 13158, 13158, 13158)
  ('game_log', 200967, 0, 0, 0)
실험군별 (노출, 클릭, 구매, CTR)  control (6180, 407, 97, 0.0659) / treatment (5820, 508, 146, 0.0873)   ← sample-shop A/B 화면과 정확히 일치
위치별 CTR  1위 0.1158 → 2위 0.1083 → 3위 0.0925 → 4위 0.0892 → 5위 0.0608   ← 위치 편향
rec_source 별 CTR  campaign_pin 0.1081 / item_cf 0.0904 / popularity 0.0632
```

**⑩ 종료**: 8070/8080/8081/8090 프로세스를 SIGTERM으로 끄고, 내장 Redis(6379)도 recommend-api 종료 때 같이 내려간 것을 `ss -ltn`으로 확인했습니다.

## 4. 알려진 한계 (3단계)

1. **피드백 루프가 오프라인 평가를 부풀림**: 재실행 후 평가에서 popularity NDCG가 0.096 → 0.139로, bpr_mf가 0.216 → 0.233으로 올랐습니다. test 기간에 들어간 시뮬레이터 이벤트는 "우리가 보여준 추천" 위에서 일어난 클릭입니다. 그래서 노출된 알고리즘(특히 인기도)에 유리합니다(노출 편향). 실무에서는 추천 노출 로그를 평가에서 분리하거나 IPS로 보정합니다. LEARNING 4장의 노출 편향 설명과 같은 현상입니다.
2. **as-of 기본값이 실행 시각**이라, 같은 데이터로 다시 돌리면 분할 경계가 몇 분씩 움직여 지표가 소수점 셋째 자리에서 달라질 수 있습니다(1단계의 "완전 재현"이 깨짐). 재현하려면 `--pipeline.transform.as-of`를 고정하세요. ingest는 여전히 전체 파일을 읽고 transform에서 as-of 이후를 버립니다.
3. **워밍업 요청도 메트릭·서빙 로그에 남습니다** (userId 1~8 × 20회 × 슬롯 4개 = 추천 640회 + 연관 160회. 처음엔 160회로 잘못 적었고 4단계에서 정정). 이벤트는 보내지 않으므로 학습 데이터에는 섞이지 않습니다. 실무에서는 워밍업 트래픽에 태그를 달아 대시보드에서 뺍니다.
4. **배치 이벤트 API는 동기 처리**입니다. 500건을 한 요청 스레드에서 파일에 쓰고 Redis를 갱신합니다. 대규모에서는 Kafka 같은 수집기로 넘기고 바로 202를 주는 구조가 맞습니다. 배치 내 이벤트 순서는 보장하지만 배치 간 순서는 보장하지 않습니다.
5. **sample-shop 상품 목록과 추천 서버 카탈로그는 여전히 별도 사본**입니다(sample-shop은 `data/raw/items/items.csv`를 30초 주기로, recommend-api는 서빙 DB `item` 테이블(publish가 적재)을 60초 주기 + 모델 전환 시 읽음. 처음엔 "같은 CSV"로 잘못 적었고 4단계에서 정정). 파이프라인 직후 최대 수십 초간 어긋날 수 있습니다. 거절된 이벤트는 "버림"으로 집계됩니다.
6. **신규 유저 정책**: 마스터에 없는 유저는 행동 기반 개인화만 되고, 레벨·결제 등급 같은 속성이 없습니다. 그래서 대상 조건이 있는 캠페인은 적용되지 않습니다(`CampaignRules`는 유저 정보를 모르면 미적용). 유저 마스터 동기화 주기를 줄이거나 가입 이벤트를 따로 받아야 합니다.
7. **다양성 정책 변경의 대가**: 개인화 후보가 한 카테고리에 몰린 유저는 카테고리 상한이 지켜지지 않을 수 있습니다(개인화 우선). 다양성을 우선하려면 `DIVERSITY_FILL` 같은 별도 사유로 인기 상품을 넣는 정책을 선택할 수 있습니다(LEARNING 2장).
8. A/B z 값은 노출 단위 독립을 가정한 근사치입니다(sample-shop README와 동일). 시뮬레이터의 클릭 확률 모델이 결과를 대부분 결정합니다.
9. Docker 기반 항목(compose, Airflow, Grafana 실행)은 여전히 미검증입니다. Airflow DAG의 as-of 템플릿은 `py_compile` 문법 검사만 했습니다.

---

# 4단계: 2·3단계 + sample-shop 리뷰 반영 (`docs/REVIEW_PHASE23.md`)

- 작업일: 2026-11-30
- 결과 요약: 높음 1~3, 중간 4~9(필수), 낮음 10~13을 전부 반영했습니다. 고친 항목마다 회귀 테스트를 붙였습니다.
  - `./gradlew build`: 84개 (pipeline 15 / recommend-api 49 / admin-console 20)
  - `cd sample-shop && ./gradlew build`: 49개
  - `cd model-server && ~/.local/bin/uv run pytest`: 18개
  - 모두 통과, 실패 0
- Gemini 추정 2건은 먼저 확인했습니다.
  - **SlotEntity merge**: 사실. 테스트로 재현했습니다.
  - **Airflow 비밀번호**: 공식 문서 기준으로 사실(entrypoint가 사용자를 만들지 않음). 고쳤지만 Docker가 없어 실행 검증은 못 했습니다.
- 동시성 회귀 테스트 2개는 수정 전 코드로 되돌리면 실패하는 것도 확인했습니다. model-server 블로킹 테스트도 `async def`로 되돌리면 실패합니다.
- 서버를 띄워 스모크 확인을 한 뒤 8070/8080/8081/8090/6379를 모두 종료했습니다. `docs/ARCHITECTURE.md`, `docs/architecture.html`, `docs/REVIEW_*.md`는 수정하지 않았고 커밋하지 않았습니다.

## 1. Gemini 추정 항목 확인

| 항목 | 확인 방법 | 결과 |
|---|---|---|
| `SlotEntity` save()가 persist 대신 merge | `SlotEntityNewnessTest`: `JpaEntityInformationSupport.getEntityInformation(SlotEntity).isNew(새 엔티티)` | **사실**. 수정 전에는 `isNew = false`(merge 경로)로 테스트가 실패했습니다. 할당 ID(slotId)라 id null 판단을 못 쓰고, 원시 `Long` `@Version`이라 version 판단도 못 했기 때문입니다. 생성 API 자체는 merge(SELECT → INSERT)로 동작하고 있었습니다(`슬롯 생성` 통합 테스트는 수정 전에도 통과). 위험은 동시 생성 시 남의 행을 UPDATE로 덮을 수 있다는 점입니다. → `@Version var version: Long? = null`로 바꿔 persist 경로로 가게 했고, 중복 slotId는 PK 위반(409)이 됩니다 |
| Airflow standalone이 admin/admin을 무시 | 공식 문서 [docker-stack/entrypoint](https://airflow.apache.org/docs/docker-stack/entrypoint.html), [2.10.5 Quick Start](https://airflow.apache.org/docs/apache-airflow/2.10.5/start.html) 확인 | **절반 확인**. entrypoint 문서: "you need to set `_AIRFLOW_WWW_USER_CREATE` to a non-empty value"(사용자 생성 조건). 우리 compose에는 이 값이 없어 USERNAME/PASSWORD가 **무시됩니다(사실)**. `standalone`이 무작위 비밀번호를 만드는지는 두 문서 모두 언급이 없어 확인하지 못했습니다(Quick Start는 "log in with the admin account details shown in the terminal"까지만). → compose에 `_AIRFLOW_DB_MIGRATE=true`, `_AIRFLOW_WWW_USER_CREATE=true`를 추가하고 주석과 README에 "미검증, 안 되면 `docker compose logs airflow`"로 안내 |

## 2. 항목별 수정과 회귀 테스트

| # | 항목 | 수정 | 회귀 테스트 |
|---|---|---|---|
| 1 | model-server 경로 순회 | `modelVersion`에 `Field(pattern=^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$)`(어기면 422). `ModelStore`도 같은 패턴 + `resolve()` 후 `is_relative_to(models_dir)` 이중 확인(심볼릭 링크로 밖을 가리켜도 거부). CURRENT 파일 내용도 같은 검증. 리뷰 예시의 `^v\d{8}-\d{6}$`는 너무 엄격해(테스트·실습용 `v1` 등) 문자 집합 제한으로 했습니다 | `test_path_traversal_version_is_rejected`(`../../etc`, `/tmp/x`, `v1/../x`, `..`, 백슬래시, 65자 → 422), `test_store_refuses_paths_outside_models_dir`(상대·절대 경로, 심볼릭 링크, CURRENT) |
| 2 | 모델 없는 model-server의 200을 성공으로 집계 | `modelVersion == null` → `applied=false, reason=NO_MODEL`, outcome `no_model`. `versionMismatch`를 받아 응답 `rerank.versionMismatch`와 outcome `version_mismatch`에 반영(재랭킹은 됐지만 다른 버전 벡터) | `Phase2IntegrationTest.modelServerWithoutModelIsNotCountedAsSuccess` |
| 3 | BOOST가 음수 점수에서 역효과 **(5단계에서 역순위 방식으로 다시 바꿈 — 5단계 2장)** | 후보 안에서 min-max로 **[0.5, 1]** 정규화한 뒤 배수를 곱합니다. 부스트는 순위를 올리기만 하고, 배수 2 이상이면 최하위도 1위로 갈 수 있습니다. 처음에는 [0.01, 1]로 했는데, 기존 `boostReordersCandidates` 테스트가 실패했습니다. 최하위 후보가 ×5로도 거의 움직이지 않았기 때문입니다. 그래서 바닥을 0.5로 올리고 이유를 주석에 적었습니다 | `CampaignRulesTest.boostNeverLowersRankEvenWithNegativeScores`(-0.1/-0.3/-0.4, 동점 점수) + 기존 테스트 통과 |
| 4 | WarmUp 실행 순서 미보장 | 진입 시 `config.refresh()` → (비어 있으면) `catalog.refresh()` → `holder.refresh()`를 직접 호출합니다(멱등). 다른 리스너 순서에 기대지 않습니다. 워밍업 중 열린 서킷(modelServer/redis/servingDb)은 끝날 때 reset | `WarmUpTest`(Mockito `InOrder`로 로드 → 추천 순서, 워밍업 중 OPEN이 된 서킷이 CLOSED로) |
| 5a | admin-console 모델 전환·롤백 경합 | `activate`/`rollback` 모두 **포인터 `FOR UPDATE`를 먼저** 잡고, 그 안에서 previous·대상 상태·데이터를 확인합니다(`switchLocked`) | `AdminConcurrencyTest.동시 롤백 두 번은 순서대로 적용된다` — 수정 전 코드(잠금 없이 previous 읽기)로 되돌리면 **실패** 확인 |
| 5b | 실험 동시 시작 | `admin_lock` 테이블의 고정 행(`experiment_running`)을 `FOR UPDATE`로 잡고 start를 한 줄로 세웁니다(MySQL에 부분 유니크 인덱스가 없어 잠금 행 방식) | `AdminConcurrencyTest.동시에 두 실험을 시작해도 RUNNING 은 하나` — 잠금을 빼면 **실패** 확인 |
| 5c | SlotEntity merge | 위 1장 | `SlotEntityNewnessTest`(수정 전 실패), `AdminConsoleIntegrationTest.슬롯 생성` |
| 6 | sample-shop SLOT_DISABLED / 2차 fallback 귀속 | `SLOT_DISABLED`면 기본 진열로 채우지 않고 빈 영역 + 안내 배너. `remember()`는 `bffFallback`이면 실험군·모델 버전을 기록하지 않고, `AbStats.group()`도 `bffFallback` 이벤트는 `(none)`(예전 기록 호환용 이중 방어) | `ShopServiceTest.운영_콘솔에서_꺼진_슬롯은…`, `기본_진열로_보여준_카드의_이벤트는_실험군_없이…`, `AbStatsTest.기본_진열_이벤트는_실험군이_있어도_none` |
| 7 | model-server async 안의 블로킹 | `/v1/rerank`를 `def`로 바꿔 FastAPI 스레드풀에서 실행합니다. chaos 지연도 `time.sleep` | `test_blocking_work_does_not_block_other_requests`(느린 로드 0.4초 × 동시 3건 < 1초). `async def`로 되돌리면 1.21초로 **실패** 확인 |
| 8 | 슬롯 검증과 사용이 다른 스냅샷 | 컨트롤러 검증을 없애고 `RecommendationService`가 한 스냅샷에서 검증하고 사용합니다(없으면 400 `UNKNOWN_SLOT`) | `unknownSlotIsRejectedInsideServiceSnapshot` + 기존 `slot=nope → 400` |
| 9 | 문서 불일치 | sample-shop README: 테스트 38 → 49(클래스별 표 갱신), 배치 전송 설명, 해결된 옛 한계를 현재 기준으로 정리. LEARNING: Airflow 백필 행(as-of 구현됨). **as-of 경계 통일**: SQL을 `ts < as-of`로 바꿔 문서의 반열린 구간 `[as-of−14일, as-of)`와 맞춤(정각 이벤트는 다음 배치 몫). EXERCISES #4·#11: "이미 구현된 것을 먼저 읽고 확장"하는 과제로 다시 씀. DEV_REPORT 3단계 정정 2건(아래) | `PipelineIntegrationTest`: as-of 정각 이벤트(`t-asof`) 제외 단언 |
| 10 | 1단계 수정의 잔여 빈틈 | `coverage()` k≤0 → 0. `PipelineIntegrationTest`가 `raw.events` 직접 INSERT 대신 **실제 JSONL 파일**(2단계 형식 줄 포함)을 써서 `ingest_api_events.sql` 파싱을 검증. `PublishStage`의 승격·전환 예외도 FAILED 처리(활성 전환이 이미 됐으면 제외). `CURRENT` 파일 갱신 실패는 로그만 남깁니다(DB 포인터가 진실). INSUFFICIENT_CANDIDATES는 **최종 목록**에 popularity 카드가 있을 때만 | `RankingMetricsTest`(coverage k≤0), `PipelineIntegrationTest`(JSONL 5줄 중 legacy 줄의 position/rec_source NULL, 깨진 staging 파일 → FAILED·활성 버전 유지·STAGED 0), `Phase2IntegrationTest.pinThatDisplacesPopularFillIsNotFallback` |
| 11 | sample-shop UI | 시작 직후와 상태 폴링 때 시작·중지 버튼 활성 상태를 갱신(`showSim`). 선호 모델은 과거 로그 디렉터리의 파일 수·최신 수정 시각이 바뀌면 다시 읽음 | `TrafficSimulatorTest.과거_로그가_바뀌면_선호_모델을_다시_읽는다`. 버튼(JS)은 자동 테스트가 없어 코드로만 확인 |
| 12 | admin-console 잔여 | 실험 목록 N+1 → `groups`에 `@BatchSize(100)`(컬렉션 fetch join + 페이지네이션은 메모리 페이징이라 피함). `admin-seed.sql`은 그룹이 하나도 없을 때만 두 그룹을 한 문장으로 삽입. `update()`에서 이름이 바뀌면 400 `NAME_IMMUTABLE`(salt와 연결) | `AdminConcurrencyTest`: 실험 6개 목록 조회 statement ≤ 3, 그룹을 a/b(30/70)로 바꾼 뒤 시드를 2번 실행해도 합 100·그룹 a/b 유지, 이름 변경 400 |
| 13 | 기타 | `_sigmoid` 수치 안정형. Grafana 패널 7을 "클라이언트 평균 vs 서버 평균"으로(p95는 참고선). 배치 이벤트를 prepare(검증)와 commit으로 나눠 **파일 append 1회 + Redis 파이프라인 1회**(`EventSink.writeAll`, `RealtimeStore.recordAll`) | `test_sigmoid_is_stable_for_extreme_values`, `FileEventSinkTest`, `RedisRealtimeStoreTest.recordAllPipelinesMixedUpdates`(실제 redis-server) |

**DEV_REPORT 3단계 정정** (본문에도 "4단계에서 정정" 표시)
- 워밍업 횟수: "160회"는 유저 단위 반복 수였습니다. 실제 호출은 **추천 640회(8유저 × 20 × 슬롯 4) + 연관 160회**입니다. 로그 문구도 "추천 640회 + 연관 160회"로 고쳤습니다.
- 추천 서버 카탈로그 출처: "같은 CSV"가 아니라 **서빙 DB `item` 테이블**(publish가 적재, 60초 주기 + 모델 전환 시)입니다. CSV를 읽는 것은 sample-shop입니다.

## 3. 스모크 확인 (실제 서버)

기존 `data/`(3단계 E2E 결과)를 그대로 두고 기동했습니다. model-server는 **빈 모델 디렉터리**(`MODELS_DIR=<scratchpad>/empty-models`)로 띄워 NO_MODEL 경로를 확인했습니다.

```
model-server health: {"status":"NO_MODEL","currentVersion":null} 503
POST /v1/rerank modelVersion=../../etc → 422, /tmp/x → 422, v1/../x → 422
POST /v1/rerank modelVersion=v20261130-132736 (모델 없음) → {"modelVersion":null,"versionMismatch":true, items=배치 순서}

recommend-api: 워밍업 완료: 추천 640회 + 연관 160회 (2248 ms), 유저 단위 첫 반복 457 ms → 마지막 11 ms
GET /v1/recommendations?userId=1 → rerank={'applied': False, 'reason': 'NO_MODEL', 'versionMismatch': False}, items [126, 218, 83]
recsys_model_server_calls_total{outcome="no_model"} 241.0        (예전이라면 outcome="success" 로 집계됐을 호출들)

sample-shop 시뮬레이터 200명 × 3세션 (배치 전송: 파일 1회 append + Redis 파이프라인)
  forwarder sent 6571 dropped 0 failedAttempts 0
  GET /admin/realtime?userId=639 → todayImpressions {"176":3,"192":3,…}, recentItems [105,40,218,64,175], backend redis
```
마지막에 8070/8080/8081/8090 프로세스를 종료했고, 내장 Redis(6379)도 함께 내려간 것을 `ss -ltn`으로 확인했습니다.
이 스모크로 `data/raw/api-events`와 `sample-shop/data`에 이벤트가 6,571건 더 쌓였고, 서빙 H2 DB에 `admin_lock` 테이블이 추가됐습니다. 처음부터 다시 하려면 `rm -rf data sample-shop/data`를 실행하세요.

## 4. 알려진 한계 (4단계)

1. **Airflow 계정 수정은 실행 검증하지 못했습니다** (Docker 없음). 공식 entrypoint 문서대로 `_AIRFLOW_WWW_USER_CREATE`를 넣었지만, 같은 컨테이너에서 `standalone`이 기존 사용자를 그대로 두는지는 문서로 확인하지 못했습니다.
2. **BOOST 점수 의미가 바뀌었습니다**: 부스트가 걸린 응답의 `score`는 원시 점수가 아니라 "후보 내 [0.5, 1] 정규화 × 배수"입니다. 정규화는 후보 목록 안에서만 상대적이라, 후보가 바뀌면 같은 상품의 부스트 후 점수도 달라집니다. **(5단계에서 역순위 점수 (1/순위) × 배수로 다시 바뀜)**
3. **경로 검증 패턴**은 문자 집합 제한(영문·숫자·`._-`, 64자)이라, `v..x` 같은 이름도 디렉터리 이름으로는 허용합니다(슬래시가 없어 하위로 못 내려가고, `resolve()` 확인으로 밖으로는 못 나감). 더 엄격하게 하려면 `v\d{8}-\d{6}`만 허용하고 테스트 데이터를 바꾸면 됩니다.
4. **실험 시작 잠금 행**은 admin-console만 씁니다. DB에 직접 `UPDATE experiment SET status='RUNNING'`을 하면 막지 못합니다(DB 제약이 아님).
5. **워밍업 호출이 메트릭에 섞입니다**: 스모크의 `no_model` 241건에는 워밍업 호출이 포함돼 있습니다. 3단계 한계 3과 같은 문제이고, 워밍업 트래픽을 태그로 구분하는 것은 남은 과제입니다.
6. **배치 이벤트 commit은 원자적이지 않습니다**: 파일 append가 성공한 뒤 Redis 파이프라인이나 보유 상품 반영이 실패할 수 있습니다(둘 다 fail-open, 다음 배치에서 보정). 응답의 `accepted`는 "검증 통과 + 파일 기록" 기준입니다.
7. sample-shop 화면(JS) 변경(중지 버튼, SLOT_DISABLED 배너)은 자동 테스트가 없습니다.

---

# 5단계: 최종 E2E (데이터를 비우고 처음부터)

- 작업일: 2026-11-30
- 결과 요약: `rm -rf data sample-shop/data`부터 3단계와 같은 순서로 다시 확인했습니다. 순서는 pipeline all → model-server → admin-console → recommend-api → sample-shop → 캠페인 → 시뮬레이터(신규 유저 포함) → A/B → pipeline 재실행 → 무중단 전환·신규 유저 개인화입니다. 4단계 수정 사항(부스트, SLOT_DISABLED, 배치 이벤트 유실 0, NO_MODEL)도 실제 서버에서 확인했습니다.
- **문제 1건을 발견해 고쳤습니다**: 4단계의 부스트 정규화([0.5, 1] × 배수)가 너무 강해서 **×1.5만으로 9위 상품이 1위**가 됐습니다. 역순위 점수(1/순위) × 배수로 바꾸고 회귀 테스트를 붙였습니다(2장).
- 최종 빌드: `./gradlew build` **85개**(pipeline 15 / recommend-api 50 / admin-console 20), `cd sample-shop && ./gradlew build` **49개**, `cd model-server && ~/.local/bin/uv run pytest` **18개**. 모두 통과, 실패 0.
- 확인을 마친 뒤 8070/8080/8081/8090과 내장 Redis 6379를 모두 종료했습니다. 커밋하지 않았습니다.

## 1. 실행 순서와 핵심 출력

```bash
rm -rf data sample-shop/data
java -jar pipeline/build/libs/pipeline-0.1.0.jar all
(cd model-server && ~/.local/bin/uv run uvicorn app.main:app --port 8090) &
java -jar admin-console/build/libs/admin-console-0.1.0.jar &
java -jar recommend-api/build/libs/recommend-api-0.1.0.jar &
(cd sample-shop && java -jar build/libs/sample-shop-0.1.0.jar) &
```

**① pipeline all** (6단계 7.0초)
```
✔ [generate] users=2000 items=300 events=202171 … 기간=2026-09-01~2026-11-30
  기준 시각 as-of=2026-11-30 15:04:30 (test 기간 2026-11-16 15:04:30 ~ as-of) | API 이벤트 0건 | 신규 유저 0명
✔ [evaluate] 평가 유저 1328명, NDCG@10: bpr_mf 0.2221 / item_cf 0.1953 / popularity 0.0963 / random 0.0235
✔ [publish]  새 활성 버전=v20261130-150433
```

**② 서버 기동** (LISTEN 8090, 6379, 8080, 8081, 8070)
```
recommend-api: 내장 Redis 시작 / 운영 설정 반영 슬롯 4개 / 모델 버전 전환 null → v20261130-150433
recommend-api: 워밍업 완료: 추천 640회 + 연관 160회 (1881 ms), 유저 단위 첫 반복 404 ms → 마지막 8 ms
sample-shop:   상품 마스터 로드: …/data/raw/items/items.csv (300개)
```

**③ 기동 직후 첫 화면** (`GET :8070/api/shop`, sample-shop → recommend-api → model-server)
```
user=1      treatment item_cf  rerank=True             201ms  [(1,98,item_cf), (2,126,item_cf), (3,83,item_cf) …]
user=9      treatment item_cf  rerank=True              16ms
user=990001 control popularity rerank=False/CONTROL_GROUP 8ms
```
기동 직후에도 기본 진열(2차 fallback)로 떨어지지 않았습니다(워밍업 효과).

**④ 캠페인 PIN/BLOCK** (shop_main 2위 = 218, 98 BLOCK, 재시작 없이 6초 안에 반영)
```
user=1 campaigns=[1]  [(1,126,item_cf), (2,218,campaign_pin), (3,83,item_cf) …]   ← 98 제외, 218 이 2위
user=9 campaigns=[1]  [(1,153,item_cf), (2,218,campaign_pin), (3,52,item_cf) …]
```

**⑤ 부스트** (슬롯 `after_purchase`를 admin-console에서 bpr_mf + 재랭킹 끔으로 바꾸고, 상품 61에 ×1.5 BOOST)
```
부스트 전 (bpr_mf 원시 점수):  1:102 3.3383 / 2:83 3.2563 / … / 8:235 2.1404 / 9:61 1.7151 / 10:106 1.6394
4단계 방식([0.5,1] 정규화):    1:61 1.0688 / 2:102 1.0000 / …            ← ×1.5 로 9위 → 1위 (과함, 2장에서 수정)
5단계 방식(1/순위 × 배수):     … / 6:127 0.1667 / 7:61 0.1667 / 8:113 0.1429 …   ← 9위 → 7위
```
이 데이터에서는 유저 1~400의 bpr_mf 상위 10개, 유저 1~300의 상위 50개 후보에 음수 점수가 없었습니다. 그래서 "음수 점수에서 역효과" 상황은 실제 E2E로 재현되지 않았고 단위 테스트(`boostNeverLowersRankEvenWithNegativeScores`)로만 확인했습니다.

**⑥ SLOT_DISABLED** (admin-console에서 `consumable_shop`을 끔 → sample-shop)
```
켜진 상태: cards=10, rec_fb=-
끈 뒤:     rec_fb=SLOT_DISABLED bff_fb=- cards=0  message: 운영 설정으로 꺼진 영역입니다 (SLOT_DISABLED) — 화면에서 숨깁니다
다시 켬:   cards=10
```
기본 진열로 채우지 않고 빈 영역으로 두며, 2차 fallback으로도 집계하지 않습니다.

**⑦ 시뮬레이터** `{"users":400,"sessionsPerUser":3,"consumableShare":0.2,"seed":1,"newUserShare":0.15}`
```
시뮬레이션 전 신규 유저(980002, 980003 … treatment): fallbackReason=NO_CANDIDATES
sessions=1200 impressions=12000 clicks=914 purchases=253 bffFallbackSessions=0 newUsers=70   (8.4초)
forwarder: enqueued=13167 sent=13167 failedAttempts=0 dropped=0          ← 배치 이벤트 유실 0
data/raw/api-events/events-2026-11-30.jsonl: 13167줄
```

**⑧ A/B** (sample-shop `GET /api/ab-stats?traffic=simulated`)
| 그룹 | 노출 | 클릭 | 구매 | CTR | CVR |
|---|---:|---:|---:|---:|---:|
| control (popularity) | 6,270 | 425 | 99 | 6.78% | 23.3% |
| treatment (item_cf) | 5,730 | 489 | 154 | 8.53% | 31.5% |

`ctrLift = +25.9%, z = 3.62`. `(none)` 그룹이 없으므로 2차 fallback 노출은 0건이고 실험군 오염도 없습니다. source별 CTR: campaign_pin 10.95% / item_cf 8.89% / popularity 6.37%.

**⑨ pipeline 재실행** (서버는 그대로) `ingest transform train evaluate publish`
```
✔ [ingest]  raw.events=215338 (그중 API 수집 13167건)
  … API 이벤트 13167건 (실험군 귀속 13167건) | 유저 마스터에 없는 신규 유저 70명의 이벤트 2273건 포함
✔ [train]   serve{… candidates=199800}   (첫 실행 193200 → +6,600행)
✔ [publish] 새 활성 버전=v20261130-150919 (이전=v20261130-150433)
recommend-api: 15:09:26 모델 버전 전환: v20261130-150433 → v20261130-150919   (재시작 없음)
model-server:  current=v20261130-150919, loaded=[…150433, …150919], users 1932 → 1998
```

**⑩ 신규 유저 개인화**
```
신규 유저 70명 중 클릭/구매한 57명 → feat.user_item_interaction_full 57명, model.user_candidates_serve 57명
980009 / 980029 / 980039 / 980043 / 980084 (treatment): v20261130-150919 fallback=None rerank=True [item_cf, campaign_pin, item_cf …]
980007 / 980021 (control): popularity (의도대로)
```

**⑪ 무중단 전환을 부하로 확인** (sample-shop `/api/shop`에 4스레드로 25초간 요청하는 중에 `publish` 실행)
```
✔ [publish] 새 활성 버전=v20261130-151046 (이전=v20261130-151003), 정리된 과거 버전=1
요청 21252  {'200': 21252, 'rec_fallback:NO_CANDIDATES': 341}      ← 오류 0, 2차 fallback 0
버전별 응답 {'v20261130-151003': 8348, 'v20261130-151046': 12904}
p50 4.1ms  p99 14.5ms  max 40.0ms
```
`NO_CANDIDATES` 341건은 노출만 받고 클릭이 없어 아직 후보가 없는 treatment 신규 유저(70명 중 13명)의 요청입니다.
(첫 시도에서는 HTTPError가 33,213건 나왔습니다. 제 부하 스크립트가 sample-shop이 모르는 유저 id로 요청해서 404 `UNKNOWN_USER`가 난 것이고 서버 문제가 아닙니다. 시뮬레이터가 방문한 유저 375명으로 다시 측정한 결과가 위 표입니다.)

**⑫ NO_MODEL** (model-server를 빈 모델 디렉터리로 재시작)
```
model-server health: {"status":"NO_MODEL","currentVersion":null} 503
sample-shop user=1: rerank=False/NO_MODEL, cards=10 (배치 순서), bff_fb=-
recommend-api rerank = {'applied': False, 'reason': 'NO_MODEL', 'versionMismatch': False}
recsys_model_server_calls_total{outcome="no_model"} 3.0    (성공으로 집계되지 않음)
정상 모델로 다시 띄운 뒤: rerank=True
```

**⑬ 웨어하우스 SQL** (DuckDB 읽기 전용)
```
stg.events: ('api', 13167, 13167, 13167, 13167)  ← 실험군·위치·rec_source 모두 채워짐 / ('game_log', 200967, 0, 0, 0)
실험군별: control (6270, 425, 99, 0.0678) / treatment (5730, 489, 154, 0.0853)   ← sample-shop A/B 와 정확히 일치
위치별 CTR: 1위 0.1242 → 2위 0.1092 → 3위 0.0917 → 4위 0.0900 → 5위 0.0683
rec_source: campaign_pin 0.1095 / item_cf 0.0889 / popularity 0.0637
신규 유저: 70명, 이벤트 2273건 / 학습 피처·서빙 후보 57명
```

**⑭ 종료**: 8070/8080/8081/8090 프로세스를 종료했고, 내장 Redis(6379)도 함께 내려간 것을 `ss -ltn`으로 확인했습니다.

## 2. 발견한 문제와 수정: 부스트가 너무 셈

- **현상**: 4단계 방식(후보 점수를 [0.5, 1]로 정규화한 뒤 × 배수)에서 ×1.5를 주자 9위 상품이 1위로 올라갔습니다. 원시 점수였다면 1.715 × 1.5 = 2.57로 5위 근처입니다. 정규화 범위가 좁아 배수가 과하게 증폭됐습니다. 반대로 바닥을 낮추면(처음 시도한 [0.01, 1]) 최하위 후보는 아무리 부스트해도 움직이지 않습니다.
- **수정**: 점수 = **(1 / 순위) × 배수**. 순위는 후보 안 점수 내림차순이고 동점은 같은 순위입니다(`CampaignRules.applyBoosts`).
  - 음수 점수에도 안전합니다.
  - 알고리즘마다 다른 점수 크기와 무관합니다.
  - 배수의 의미가 순위로 설명됩니다. 예를 들어 ×2면 2위가 1위와 같은 점수가 되고, ×1.5면 9위가 6~7위 근처로 갑니다.
  - 부스트가 걸린 응답의 `score`는 순위 점수입니다.
- **회귀 테스트**: `CampaignRulesTest.modestBoostMovesItemModestly`. 실제 E2E의 bpr_mf 점수 분포를 그대로 써서, ×1.5를 준 9위가 5~7위로 가는지 확인합니다. 4단계 방식이면 1위라 실패하고, 동점 처리도 함께 확인합니다. 기존 `boostReordersCandidates`와 `boostNeverLowersRankEvenWithNegativeScores`(배수만 새 방식에 맞게 조정)도 통과합니다.
- recommend-api만 다시 빌드해 재시작한 뒤 같은 시나리오에서 9위 → 7위를 확인했습니다(1장 ⑤).

## 3. 알려진 한계 (5단계)

1. **음수 BPR 점수 상황은 실제 데이터로 재현하지 못했습니다**(이 합성 데이터의 서빙 후보에는 음수가 없음). 단위 테스트로만 확인했습니다.
2. **역순위 부스트는 점수 간격을 버립니다**: 1위와 2위의 원시 점수 차이가 아주 크든 작든 같은 1 대 0.5로 봅니다. 그래서 "점수가 압도적인 1위"도 ×2 부스트를 받은 2위와 동점이 됩니다. 운영자에게 "배수 = 순위 기준"이라고 안내해야 합니다(`CampaignRules` 주석).
3. **재실행 후 평가 지표 상승은 개선이 아닙니다**: popularity NDCG 0.096 → 0.140, bpr_mf 0.222 → 0.239. 시뮬레이터 이벤트가 test 기간에 들어가면서 노출 편향이 생겼기 때문입니다(3단계 한계 1과 같음).
4. 부하 확인은 같은 머신에서 4스레드 25초라 처리량 측정이 아니라 "전환 중 오류가 없다"는 확인입니다.
5. Docker 기반 항목(compose, Airflow, Grafana 실행)은 여전히 미검증입니다.

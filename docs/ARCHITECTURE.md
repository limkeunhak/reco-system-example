# 추천 시스템 동작 흐름 (아키텍처 다이어그램)

> 추천이 어떻게 만들어져서 게임 상점 화면에 뜨고, 유저 행동이 다시 학습 데이터로 돌아오는가를 그림으로 정리했다.
> 다이어그램은 Mermaid다. GitHub, IntelliJ(Mermaid 플러그인), VS Code(Markdown Preview Mermaid Support)에서 렌더링된다.
> 같은 내용의 HTML 판: `docs/architecture.html`. 개념 설명은 `docs/LEARNING.md`, 실행 방법은 `README.md`.

---

## 1. 한 장으로 보는 전체 그림

세 개의 세계가 **서빙 DB** 를 중심으로 맞물린다.

- **온라인 서빙** (ms 단위): 게임 서버가 추천을 요청하면 미리 계산된 후보를 꺼내 다듬어 돌려준다.
- **운영** (사람이 조작): 게임팀 운영자가 슬롯·캠페인·실험·모델 버전을 바꾼다.
- **오프라인 배치** (분~시간 단위): 쌓인 이벤트로 모델을 다시 학습하고, 검증을 통과한 결과만 새 버전으로 올린다.

```mermaid
flowchart LR
    subgraph CLIENT["게임 쪽"]
        UI[웹 상점 화면]
        SHOP["sample-shop :8070<br/>게임 서버(BFF)"]
    end

    subgraph ONLINE["온라인 서빙"]
        API["recommend-api :8080"]
        L1[(Caffeine L1)]
        REDIS[("Redis<br/>최근 행동 · 노출 빈도 · L2 캐시")]
        MS["model-server :8090<br/>FastAPI 실시간 재랭킹"]
    end

    subgraph OPS["운영"]
        ADMIN["admin-console :8081<br/>Kotlin · JPA + MyBatis"]
    end

    DB[("서빙 DB<br/>MySQL / H2")]

    subgraph OFFLINE["오프라인 배치 (Airflow DAG)"]
        LOG[이벤트 파일<br/>data/raw]
        DWH[("웨어하우스<br/>Snowflake / DuckDB")]
        PIPE["pipeline<br/>transform · train · evaluate"]
        FILES[모델 파일<br/>data/models/버전]
    end

    UI --> SHOP
    SHOP -- "① GET /v1/recommendations" --> API
    API --> L1 --> REDIS --> DB
    API -- "② POST /v1/rerank (100ms)" --> MS
    SHOP -- "③ POST /v1/events/batch<br/>노출·클릭·구매" --> API
    API -- 최근 행동 · 노출 수 --> REDIS
    API -- 이벤트 기록 --> LOG
    ADMIN -- 슬롯 · 캠페인 · 실험 --> DB
    API -. "5초 폴링<br/>GET /internal/serving-config" .-> ADMIN
    LOG -- ingest --> DWH --> PIPE
    PIPE -- "publish<br/>(검증 통과 시)" --> DB
    PIPE -- 모델 파일 승격 --> FILES
    FILES -. 핫 리로드 .-> MS
```

핵심 원칙은 하나다. **무거운 계산은 오프라인에서 미리 해 두고, 온라인은 꺼내서 다듬기만 한다.**
실시간으로 꼭 필요한 계산(최근 행동 반영)만 model-server가 짧은 시간 제한 안에서 한다.

---

## 2. 모듈과 포트

| 모듈 | 언어 / 기술 | 포트 | 역할 |
|---|---|---|---|
| `pipeline` | Java 21, Spring Boot CLI, DuckDB | - | 배치: generate → ingest → transform → train → evaluate → publish (+ rollback) |
| `recommend-api` | Java 21, Spring Boot 3.5, Caffeine, Resilience4j, Redis | 8080 | 추천 서빙, 이벤트 수집, 운영 지표 |
| `admin-console` | **Kotlin 2.3**, Spring Boot 3.5, JPA + MyBatis | 8081 | 운영 콘솔 백엔드: 슬롯, 캠페인, 실험, 모델 버전, 감사 로그, 통계 |
| `model-server` | Python 3.13, FastAPI | 8090 | 실시간 재랭킹 (BPR 벡터 + 세션 행동) |
| `sample-shop` | Java 21, Spring Boot (독립 Gradle) | 8070 | 게임 서버 역할 BFF + 웹 상점, 트래픽 시뮬레이터, A/B 결과 |
| `airflow/` | Airflow DAG | - | 배치 스케줄링 (파일만, Docker 필요) |
| `ops/` | Prometheus, Grafana | - | 모니터링 대시보드 (파일만, Docker 필요) |

---

## 3. 이 샘플과 실무의 대응

| 역할 | 이 샘플 (로컬) | 실무에서 흔한 구성 |
|---|---|---|
| 원천 로그 | `data/raw` CSV/JSON 파일 | 게임 서버 로그 → Kafka / S3 |
| 데이터 웨어하우스 | DuckDB 파일 | **Snowflake** (Stage + `COPY INTO`, Snowpipe) |
| 파이프라인 스케줄링 | 수동 실행, `airflow/dags/recommendation_pipeline.py` | **Airflow**, Snowflake Task |
| 학습 | Java로 직접 구현 (인기도, Item CF, BPR) | Python (implicit, LightFM, PyTorch), Spark |
| 모델 서빙 | **FastAPI** model-server | FastAPI / Triton / SageMaker 등 |
| 서빙 DB | H2 (MySQL 모드) | **MySQL** |
| 실시간 저장소 | 내장 Redis | **Redis** 클러스터 |
| 운영 콘솔 | admin-console (Kotlin) | 사내 백오피스 + SSO·권한·승인 |
| 모니터링 | Actuator + Micrometer, Grafana JSON | Prometheus + **Grafana**, 알림 |

---

## 4. 오프라인 파이프라인

```mermaid
flowchart TB
    G["generate<br/>GenerateStage"] --> I["ingest<br/>IngestStage · ingest.sql · ingest_api_events.sql"]
    I --> T["transform<br/>TransformStage · transform_clean.sql · transform_features.sql"]
    T --> TR["train<br/>TrainStage: PopularityModel · ItemCfModel · BprMfModel"]
    TR --> E["evaluate<br/>EvaluateStage · RankingMetrics"]
    E --> P{"publish<br/>PublishStage: 품질 게이트"}
    P -- 통과 --> OK["서빙 DB에 새 버전 적재<br/>active_model_version 전환<br/>모델 파일 승격 (ModelFiles)"]
    P -- 실패 --> KEEP["FAILED 기록<br/>이전 버전 유지"]
```

웨어하우스(DuckDB) 안의 데이터 흐름:

```mermaid
flowchart LR
    subgraph raw["raw: 원천 그대로"]
        R1[raw.users]
        R2[raw.items]
        R3[raw.events]
    end
    subgraph stg["stg: 정제"]
        S1[stg.events]
        S2[stg.items]
    end
    subgraph feat["feat: 피처 · 분할"]
        F0[feat.split_info]
        F1[feat.train_events / test_events]
        F2["feat.user_item_interaction<br/>구매 > 클릭 > 노출 가중"]
        F3[feat.item_popularity]
        F4[feat.test_ground_truth]
    end
    subgraph model["model: 학습 결과"]
        M1["model.user_candidates_eval / _serve"]
        M2["model.item_similarity_*"]
        M3["model.popular_*"]
        M4[model.eval_result]
    end
    raw --> stg --> feat --> model
```

**eval과 serve를 왜 두 번 학습하나?** 평가용(`_eval`)은 분할 시점 이전 데이터만으로 학습해서 test 기간을 맞혀 본다.
서빙용(`_serve`)은 전체 데이터로 다시 학습해서 최신 행동까지 반영한다. 평가로 "이 방법이 괜찮다"를 확인하고, 실제 서빙에는 가장 최신 데이터를 쓴다.

**왜 시간 기준으로 나누나?** 무작위로 나누면 미래의 구매를 보고 과거를 맞히는 셈이 되어 점수가 부풀려진다(데이터 누수).
분할 기준은 **배치 기준 시각 as-of**(`pipeline.transform.as-of`, Airflow의 `data_interval_end`)다. 데이터 안의 `MAX(ts)`를 쓰면 미래 시각 이벤트 한 건에 분할이 통째로 밀린다.
API도 서버 시각보다 5분 넘게 미래인 이벤트는 400(`INVALID_TS`)으로 거절한다.

그 밖의 시점·정합성 규칙:
- 평가 경로는 분할 시점 이전에 출시된 상품(`released_at <= cutoff`)만 쓴다. 상품 마스터에도 시점이 있다(SCD).
- 유저 마스터에 없는 신규 유저의 이벤트도 버리지 않는다(`transform_clean.sql`의 `LEFT JOIN`, `is_new_user`). 그래야 cold start 유저가 다음 배치에서 개인화된다.
- API 이벤트는 `request_id, model_version, experiment_group, position, rec_source`까지 `raw.events` → `stg.events`에 적재된다(`ingest_api_events.sql`). 게임 로그 행은 NULL.

서빙 DB에 올라가는 테이블: `rec_user_candidate`, `rec_item_similarity`, `rec_popular_item`(모두 `model_version` 컬럼으로 버전 구분), `user_profile`, `model_version`, `active_model_version`.

---

## 5. 추천 요청 한 번의 처리

`GET /v1/recommendations?userId=123&slot=shop_main&size=10`

```mermaid
sequenceDiagram
    autonumber
    participant S as sample-shop (게임 서버)
    participant A as recommend-api
    participant C as 캐시 L1 Caffeine → L2 Redis
    participant D as 서빙 DB
    participant M as model-server

    S->>A: GET /v1/recommendations (타임아웃 300ms)
    A->>A: 운영 설정 스냅샷 (ServingConfigHolder)
    A->>A: 알고리즘 결정: 슬롯 전략 또는 실험 버킷 (ExperimentAssigner)
    A->>C: 후보 조회
    alt 캐시 miss
        C->>D: SELECT rec_user_candidate (서킷브레이커)
    end
    C-->>A: 배치 후보 (점수순)
    opt 재랭킹 대상 슬롯 · control 그룹 아님
        A->>M: POST /v1/rerank (최근 행동 포함, 100ms)
        M-->>A: 새 순서 (실패하면 배치 순서 유지)
    end
    A->>A: 캠페인 BOOST → 필터(보유 · 판매중지 · BLOCK · 노출 빈도) → 다양성 → 인기도 채우기 → 캠페인 PIN
    A-->>S: items, modelVersion, experiment, rerank, matchedCampaigns, fallback, requestId
    S->>A: POST /v1/events/batch (200건씩, 같은 requestId · position · source)
```

| 단계 | 하는 일 | 코드 |
|---|---|---|
| 후보 생성 | 배치가 미리 계산한 유저별 Top-N | `pipeline` train/publish, `ServingRepository` |
| 실시간 재랭킹 | 최근 행동과 가까운 상품을 앞으로 | `model-server/app/rerank.py`, `ModelServerClient` |
| 운영 정책 | 부스트, 고정 노출(PIN), 제외(BLOCK) | `admin-console` campaign, `service/CampaignRules.java` |
| 필터링 | 보유 1회성 상품, 판매중지, 노출 빈도 초과 | `CandidatePostProcessor`, `RealtimeStore` |
| 다양성 · 보충 | 카테고리 편중 완화, 부족분 인기 상품 | `CandidatePostProcessor` |

**다양성과 보충의 순서**: 개인화(카테고리 상한) → 개인화(상한 해제) → 인기(상한) → 인기(해제). 개인화 후보가 충분하면 다양성을 위해 인기 상품을 섞지 않는다.
섞으면 장애 감시용 fallback 지표가 오염되고 A/B 실험군에 다른 알고리즘이 끼어든다. 대가로, 한 카테고리에 몰린 유저는 카테고리 상한이 지켜지지 않을 수 있다(`CandidatePostProcessor` 주석).

**이벤트는 왜 배치로 보내나?** 한 건씩 보냈더니 시뮬레이터 속도(초당 약 1,700건)를 못 따라가 1,983건이 유실됐다.
`POST /v1/events/batch`로 최대 500건을 묶어 보내고, 거절된 건만 index와 사유로 돌려받는다(부분 성공). sample-shop은 200건씩 보낸다.

**requestId·position·source가 왜 필요한가?** 클릭이 "어떤 모델·실험군·운영 정책이 몇 번째 자리에 보여준 추천"에서 나왔는지 연결해야
CTR로 모델을 비교하고, 위치 효과(위에 있어서 눌린 것)를 보정하고, 캠페인 성과를 따로 잴 수 있다.

---

## 6. 운영 콘솔 → 서빙 반영

게임팀의 운영 목적(이벤트 기간 특정 상품 밀기, 판매 종료 상품 빼기)은 모델이 모른다. 그래서 운영 정책 계층이 따로 있다.

```mermaid
sequenceDiagram
    participant O as 운영자
    participant AC as admin-console
    participant D as 서빙 DB
    participant A as recommend-api (여러 대)

    O->>AC: POST /api/campaigns (PIN · BOOST · BLOCK, 기간, 대상)
    AC->>AC: 규칙 검증 (CampaignRules.kt) · 낙관적 락 (@Version)
    AC->>D: campaign, campaign_item 저장 + audit_log (같은 트랜잭션)
    loop 5초마다
        A->>AC: GET /internal/serving-config (If-None-Match: ETag)
        alt 변경 없음
            AC-->>A: 304
        else 변경됨
            AC-->>A: 슬롯 + 활성 캠페인 + 진행 중 실험
            A->>A: 스냅샷 교체 (재시작 없음)
        end
    end
```

- **JPA vs MyBatis**: 엔티티 CRUD·연관관계·`@Version`은 JPA, 동적 검색·집계·다른 시스템(pipeline) 소유 테이블은 MyBatis.
- **ETag + 폴링**: 바뀐 게 없으면 304로 가볍게 끝난다. 서버마다 최대 5초 늦게 반영될 수 있다.

---

## 7. 장애가 나도 화면은 비지 않는다

방어선이 여러 겹이다. 어느 하나가 죽어도 상점 화면에는 무언가 뜬다.

```mermaid
flowchart TB
    REQ[상점 화면 요청] --> SHOP{sample-shop →<br/>recommend-api 응답?}
    SHOP -- "타임아웃 · 연결 거부 · 5xx" --> BFF["2차 fallback<br/>게임 서버 기본 진열"]
    SHOP -- 응답 --> API
    subgraph API["recommend-api 내부"]
        CB{DB 서킷 열림?} -- 열림 --> POP["1차 fallback<br/>메모리의 인기 목록"]
        CB -- 닫힘 --> CAND[후보 조회]
        CAND --> RR{model-server 응답?}
        RR -- "100ms 초과 · 실패" --> BATCH[배치 순서 그대로]
        RR -- 성공 --> RER[재랭킹 순서]
        CAND --> RD{Redis 응답?}
        RD -- 실패 --> OPEN["fail-open<br/>빈도 제한 · 최근 행동 없이 진행"]
    end
```

| 장애 | 동작 | 응답 표시 |
|---|---|---|
| model-server 다운 | 배치 순서로 응답 | `rerank.applied=false` |
| Redis 다운 | 빈도 제한·최근 행동 없이 진행 | 정상 응답 |
| 서빙 DB 다운 | 서킷 OPEN, 인기 목록 | `fallback=true` |
| admin-console 다운 | 마지막으로 받은 설정 유지 | 정상 응답 |
| recommend-api 다운 | 게임 서버 기본 진열 | sample-shop 배너 |

**배포 직후 첫 요청이 느린 문제**: JIT 컴파일과 DB·Redis·model-server 첫 연결 때문에 첫 요청이 700ms를 넘어 게임 서버 타임아웃(300ms)에 걸렸다.
그래서 readiness를 열기 전에 추천 경로를 160회 미리 태운다(`ops/WarmUp.java`, `recsys.warm-up.*`). 첫 요청 321ms → 마지막 8ms.

보유 상품·유저 프로필·연관 상품 조회가 실패하면 fail-open으로 진행하되 `recsys_fail_open_total{dependency}`로 센다. 조용히 삼키면 이미 산 상품이 다시 노출되는 걸 알아챌 수 없다.

운영 중 볼 지표(Grafana `ops/grafana/dashboards/recsys-overview.json`): 그룹별 요청 수, p95/p99 지연, fallback 비율과 사유,
model-server 에러율·지연, L1/L2 캐시 적중률, 서킷 상태, Redis 오류.

---

## 8. 모델 교체는 포인터 하나로

```mermaid
sequenceDiagram
    participant P as pipeline (PublishStage)
    participant D as 서빙 DB
    participant F as data/models
    participant A as recommend-api
    participant M as model-server

    Note over D: active_model_version = v1
    P->>D: v2 STAGED 등록, rec_* 테이블에 v2 행 적재 (v1 그대로)
    P->>P: 품질 게이트 (건수 · 커버리지 · 지표 하한)
    alt 통과
        P->>F: ① v2 모델 파일을 버전 디렉터리로 승격
        P->>D: ② active_model_version = v2 (previous = v1)
        P->>F: ③ CURRENT 갱신 (임시 파일 + rename)
        A->>D: 5초 폴링 → v2 감지
        A->>A: 카탈로그 먼저 갱신 → 전환 → 캐시 비움
        M->>F: 5초 감시 → v2 벡터 로드
    else 게이트 실패 · 적재 중 예외
        P->>D: v2 FAILED, 행 삭제
    end
    Note over D: 롤백 = 포인터를 previous로 (admin-console POST /api/models/rollback)
```

- **파일을 먼저 올리는 이유**: recommend-api가 새 버전으로 바뀌면 바로 model-server에 v2를 요청한다. 그때 v2 파일이 없으면 재랭킹이 버전 불일치로 처리된다. 그래서 파일 승격 → DB 포인터 전환 → CURRENT 갱신 순서다(`PublishStage`).
- **상품 목록을 먼저 바꾸는 이유**: 새 버전에 신상품이 있는데 카탈로그가 옛것이면 후보가 전부 "모르는 상품"으로 걸러져 빈 추천이 나간다. 그래서 `ActiveModelHolder.refresh()`는 카탈로그를 먼저 갱신하고, 실패하거나 비어 있으면 전환하지 않는다. readiness도 카탈로그가 비면 OUT_OF_SERVICE.
- **롤백**은 한 트랜잭션에서 포인터 행을 잠그고(`FOR UPDATE`) 확인과 전환을 함께 한다. publish 선행 조건(eval_result 등)은 STAGED 등록 전에 확인한다.
- Redis L2 캐시 키에 버전이 들어가 있어서(`cand:{version}:{algo}:{user}`) 전환하면 자연히 새 키를 쓴다.

---

## 9. A/B 테스트와 피드백 루프

```mermaid
flowchart LR
    U[유저] --> H["MD5(salt:userId) → 0~99<br/>ExperimentAssigner"]
    H -- "control 0~49" --> A["인기도 · 재랭킹 없음"]
    H -- "treatment 50~99" --> B["Item CF + 재랭킹"]
    A --> EV["이벤트<br/>requestId · group · version · position · source"]
    B --> EV
    EV --> SHOPAB["sample-shop A/B 화면<br/>CTR · CVR"]
    EV --> WH[웨어하우스]
    WH --> NEXT[다음 학습]
```

- 실험 이름을 salt로 섞는 이유: salt 없이 userId만 해시하면 모든 실험에서 같은 유저들이 늘 같은 쪽에 몰린다.
- 실험 정의와 트래픽 비율은 admin-console에서 관리한다. 진행 중 비율 변경을 막는 이유: 버킷 경계가 움직이면 유저가 다른 군으로 옮겨가 비교가 깨진다.
- sample-shop의 트래픽 시뮬레이터로 가상 유저를 돌리면 실험군별 CTR 차이를 볼 수 있고, 그 이벤트가 다음 학습 데이터가 된다.

---

## 10. 협업 필터링 한눈에

```mermaid
flowchart LR
    subgraph hist["구매 이력"]
        U1["유저1: 검A, 코스튬X"]
        U2["유저2: 검A, 코스튬X, 물약"]
        U3["유저3: 검A, 물약"]
    end
    hist --> SIM["상품 간 코사인 유사도 (ItemCfModel)<br/>검A ↔ 코스튬X 높음"]
    SIM --> REC["유저4가 검A를 샀다면 → 코스튬X 추천"]
```

- Item CF: "이 상품을 산 사람들이 함께 산 상품". `ItemCfModel`
- BPR 행렬분해: 유저와 상품을 벡터로 만들어 "산 것 > 안 산 것"이 되도록 학습. `BprMfModel`. 이 벡터를 model-server가 재랭킹에 쓴다.
- 약점은 **cold start**(이력 없는 유저·상품). 그래서 인기도 fallback이 늘 함께 있다.

---

## 11. 실제로 돌려 본 결과 (2026-11-30, 3단계 E2E)

데이터를 지우고 처음부터: 파이프라인 → 서버 5개 → 시뮬레이터(가상 유저 400명, 1,200세션, 15%는 신규 유저) → 파이프라인 재실행. 자세한 출력은 `docs/DEV_REPORT.md` 3단계.

- 운영 콘솔 캠페인(218번 2위 고정, 98번 제외)이 재시작 없이 6초 안에 상점 화면에 반영
- 시뮬레이터 이벤트 13,158건 전부 웨어하우스 도착 (배치 API 도입 전에는 1,983건 유실)
- 재실행 5초 뒤 새 모델 버전으로 전환, 클릭·구매한 신규 유저 60명이 개인화 추천을 받기 시작

| A/B | 노출 | 클릭 | 구매 | CTR | CVR |
|---|---:|---:|---:|---:|---:|
| control (인기도) | 6,180 | 407 | 97 | 6.59% | 23.8% |
| treatment (Item CF + 재랭킹) | 5,820 | 508 | 146 | 8.73% | 28.7% |

CTR 상승 +32.5%, z = 4.42. 웨어하우스 SQL로 다시 집계해도 sample-shop A/B 화면과 같았다.
단, 시뮬레이터가 "선호 카테고리면 4배 더 클릭"하도록 만들어져 있어서 개인화가 이기는 건 당연하다. 실제 효과 크기가 아니라 측정이 끝까지 이어지는지 보는 용도다.

**위치 편향** (노출 위치별 CTR): 1위 11.6% → 2위 10.8% → 3위 9.3% → 4위 8.9% → 5위 6.1%. 클릭이 "좋아서"인지 "위에 있어서"인지 나눠 보려면 position이 필요하다.

**노출 편향** (오프라인 NDCG@10): 첫 실행 인기도 0.096 / Item CF 0.195 / BPR 0.216 → 피드백 후 재실행 인기도 0.139 / BPR 0.233.
test 기간의 클릭이 "우리가 보여준 추천" 위에서 일어났기 때문에 노출된 알고리즘이 평가에서 유리해진다. 실무에서는 추천 노출 로그를 평가에서 분리하거나 IPS로 보정한다.

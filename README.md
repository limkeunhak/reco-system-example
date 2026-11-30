# 게임 상점 상품 추천 시스템 — 학습용 샘플

게임 상점 상품 추천의 전 과정을 **로컬에서 작게, 처음부터 끝까지** 돌려보는 프로젝트입니다.
데이터 생성부터 시작해 적재, 피처 생성, 모델 학습, 오프라인 평가, 버전 배포, 서빙 API, 이벤트 수집을 거쳐 다시 학습으로 돌아갑니다.

- 스택: Java 21 / **Kotlin 2.3** (운영 콘솔), Spring Boot 3.5, JPA + MyBatis, **Python 3.13 + FastAPI** (모델 서빙), Redis, Gradle 멀티모듈
- 서빙 DB: H2 (`MODE=MySQL`) — 실제 MySQL용 프로필(`mysql`)과 `docker-compose.yml`도 들어 있습니다
- 데이터 웨어하우스: DuckDB 파일 — Snowflake를 대신하며, SQL은 Snowflake에서도 거의 그대로 돕니다
- 스케줄러·모니터링: Airflow DAG(`airflow/dags/`), Grafana 대시보드(`ops/grafana/`) — 파일과 docker-compose로 제공
- 개념 설명과 코드 위치 매핑: [`docs/LEARNING.md`](docs/LEARNING.md) · 실습 과제: [`docs/EXERCISES.md`](docs/EXERCISES.md) · 개발 결과: [`docs/DEV_REPORT.md`](docs/DEV_REPORT.md)

## 구조

```
                     ┌──────────────── pipeline (배치 CLI, Airflow DAG 가 단계별로 호출) ────────────────┐
 게임 서버 로그        │ generate → ingest → transform → train → evaluate → publish                      │
 data/raw/events/      │            └──── DuckDB (Snowflake 대체) ─────┘     │                │           │
 data/raw/api-events/  └──────────────────────────────────────────────────────│────────────────│───────────┘
        ▲                                         data/models/<버전>/bpr_mf.json      서빙 DB (H2 / MySQL)
        │                                         data/models/CURRENT          rec_* (버전별), active_model_version,
        │                                                 │                    item, user_profile, user_owned_item,
        │                                                 ▼                    rec_slot, campaign*, experiment*, audit_log
        │                                   ┌─ model-server (FastAPI :8090) ─┐        ▲            ▲
        │                                   │ POST /v1/rerank 최근행동 재랭킹 │        │ 조회        │ JPA / MyBatis
        │                                   └───────────────▲────────────────┘        │            │
        │                                     100ms 타임아웃 │ + 서킷                  │   ┌── admin-console (Kotlin :8081) ──┐
 ┌──────┴──────────────── recommend-api (Spring :8080) ─────┴─────────────────────────┴─┐ │ 슬롯 / 캠페인(pin·boost·block)    │
 │ 운영 설정 → 알고리즘 결정 → 후보(L1 Caffeine → L2 Redis → DB) → 재랭킹 → 캠페인 부스트  │ │ 실험 / 모델 버전 전환·롤백        │
 │ → 필터(보유·판매중지·block·노출빈도) → 다양성 → 인기도 채움 → 캠페인 고정 노출          │ │ 감사 로그 / 통계                  │
 │ POST /v1/events → JSONL + Redis(최근 행동, 노출 횟수)                                │◀┤ GET /internal/serving-config      │
 └──────────────────────────────────────────────┬──────────────────────────────────────┘ │ (5초 폴링, ETag)                  │
                                                ▼                                         └───────────────────────────────────┘
                                   Redis (내장 또는 compose) · /actuator/prometheus → Prometheus → Grafana
```

| 모듈 | 언어 | 하는 일 | 주요 코드 |
|---|---|---|---|
| `pipeline` | Java | 6단계 배치 + 롤백, model-server용 모델 파일 내보내기 | `stage/*Stage.java`, `resources/sql/*.sql`, `model/*Model.java`, `support/ModelFiles.java` |
| `recommend-api` | Java | 추천 서빙, 이벤트 수집, 운영 설정·재랭킹·Redis 연동 | `service/RecommendationService.java`, `service/CampaignRules.java`, `service/ModelServerClient.java`, `realtime/*`, `config/ServingConfigHolder.java` |
| `admin-console` | **Kotlin** | 운영 콘솔 백엔드 (슬롯, 캠페인, 실험, 모델 버전, 감사 로그) | `campaign/*`, `experiment/Experiment.kt`, `model/ModelVersion.kt`, `internal/ServingConfig.kt`, `resources/mapper/*.xml` |
| `model-server` | **Python** | 실시간 재랭킹 (BPR 벡터 + 최근 행동) | `app/main.py`, `app/rerank.py`, `app/model_store.py` |
| `sample-shop/` | Java | 추천을 **소비하는** 샘플 게임 상점 (게임 서버/BFF + 웹 화면 + 트래픽 시뮬레이터 + A/B 결과). 독립 Gradle 프로젝트, 포트 8070 | `sample-shop/README.md` |
| `airflow/` | Python | 배치 DAG (ingest → … → publish) | `dags/recommendation_pipeline.py`, `Dockerfile` |
| `ops/` | JSON/YAML | Prometheus 설정, Grafana 대시보드 | `grafana/dashboards/recsys-overview.json` |
| `db/` | SQL | 서빙 스키마 + 운영 콘솔 스키마·시드 | `serving-schema.sql`, `admin-schema.sql`, `admin-seed.sql` |

## 1. JDK 21 설치 (sudo 없이, 사용자 영역)

이 환경에서는 Eclipse Temurin JDK 21 tarball을 `~/.local/jdk`에 풀어서 썼습니다.

```bash
mkdir -p ~/.local/jdk && cd ~/.local/jdk
curl -sSL -o jdk21.tar.gz "https://api.adoptium.net/v3/binary/latest/21/ga/linux/x64/jdk/hotspot/normal/eclipse"
tar xzf jdk21.tar.gz && rm jdk21.tar.gz
ln -sfn "$(ls -d jdk-21*/ | head -1)" current

# ~/.bashrc 에 추가
export JAVA_HOME=$HOME/.local/jdk/current
export PATH=$JAVA_HOME/bin:$PATH

java -version   # openjdk version "21.0.x"
```

SDKMAN을 써도 됩니다: `curl -s "https://get.sdkman.io" | bash` → `sdk install java 21.0.x-tem`.
Gradle은 따로 설치하지 않아도 됩니다. 저장소에 들어 있는 Gradle Wrapper(`./gradlew`, 8.14.3)를 씁니다.

## 1-2. Python 3.13 + uv 설치 (model-server 용, 사용자 영역)

pip 없이 [uv](https://docs.astral.sh/uv/) 하나로 Python 설치와 가상환경, 의존성을 관리합니다.

```bash
# 공식 릴리스 tarball 을 받아 체크섬 확인 후 ~/.local/bin 에 복사
cd /tmp && curl -sSLO https://github.com/astral-sh/uv/releases/latest/download/uv-x86_64-unknown-linux-gnu.tar.gz \
  && curl -sSLO https://github.com/astral-sh/uv/releases/latest/download/uv-x86_64-unknown-linux-gnu.tar.gz.sha256 \
  && sha256sum -c uv-x86_64-unknown-linux-gnu.tar.gz.sha256 \
  && tar xzf uv-x86_64-unknown-linux-gnu.tar.gz && cp uv-x86_64-unknown-linux-gnu/uv* ~/.local/bin/
uv python install 3.13
cd model-server && uv sync          # .venv 생성 + 의존성 설치 (uv.lock 기준)
uv run pytest -q                    # 테스트
```

## 2. 빌드와 테스트

```bash
./gradlew build                          # Java/Kotlin 컴파일 + 테스트 (pipeline, recommend-api, admin-console)
(cd model-server && uv run pytest -q)    # Python 테스트
(cd sample-shop && ./gradlew build)      # 샘플 상점 (독립 Gradle 프로젝트)
```

## 3. 실행 순서

### ① 파이프라인 전체 실행 (약 10초)

```bash
./gradlew :pipeline:bootRun --args='all'
```

단계를 하나씩 실행할 수도 있습니다.

```bash
./gradlew :pipeline:bootRun --args='generate'            # 합성 로그 생성 → data/raw/
./gradlew :pipeline:bootRun --args='ingest transform'    # DuckDB 적재 + 피처 생성
./gradlew :pipeline:bootRun --args='train evaluate'      # 학습 + 오프라인 평가 → data/reports/evaluation.md
./gradlew :pipeline:bootRun --args='publish'             # 서빙 DB 배포 (검증 통과 시 버전 전환)
./gradlew :pipeline:bootRun --args='rollback'            # 직전 버전으로 되돌리기
```

설정은 `--pipeline.xxx=값`으로 덮어씁니다. 같은 결과를 재현하려면 배치 기준 시각을 고정하세요: `--pipeline.transform.as-of=2026-11-30T00:00:00` (기본은 실행 시각). 예를 들어 `--args='publish --pipeline.publish.min-ndcg=0.9'`로 실행하면 품질 게이트에서 일부러 떨어집니다.
배포한 JAR로 실행하려면 `./gradlew :pipeline:bootJar` 후 `java -jar pipeline/build/libs/pipeline-0.1.0.jar all`을 씁니다. 반드시 **프로젝트 루트에서** 실행하세요.

종료 코드: `0` 성공 / `1` 오류 / `3` 검증 실패(배포 거부). `./gradlew bootRun`을 거치면 0이 아닌 코드는 모두 Gradle 실패(1)로 바뀝니다. 스케줄러에서 종료 코드로 분기해야 한다면 `java -jar`로 실행하세요.

### ② model-server, admin-console 기동

```bash
# 터미널 1: 모델 서버 (data/models/CURRENT 버전을 로드, 5초마다 변경 감시)
cd model-server && uv run uvicorn app.main:app --port 8090
# 터미널 2: 운영 콘솔 (서빙 DB 공유, 시작 시 운영 테이블 생성 + 기본 슬롯/실험 시드)
./gradlew :admin-console:bootRun
```

### ③ API 서버 기동

```bash
./gradlew :recommend-api:bootRun
# 또는: ./gradlew :recommend-api:bootJar && java -jar recommend-api/build/libs/recommend-api-0.1.0.jar
```

포트는 8080입니다. 기본 설정에서 recommend-api는 **내장 Redis를 6379 포트에 직접 띄웁니다** (`recsys.redis.embedded=true`).
docker compose의 Redis를 쓰려면 `--recsys.redis.embedded=false`로 실행하고, Redis 없이 돌리려면 `--recsys.redis.enabled=false`(메모리 대체 구현)를 씁니다.
model-server나 admin-console이 꺼져 있어도 API는 정상 응답합니다. 재랭킹을 생략하고, 운영 설정은 마지막으로 받은 값(없으면 `application.yml` 기본값)을 씁니다.

파이프라인과 API는 같은 H2 파일(`data/serving/recsys.mv.db`)을 `AUTO_SERVER=TRUE`로 공유합니다.
그래서 **API를 켜 둔 채로** 파이프라인을 다시 돌리면, 재시작 없이 약 5초 안에 새 모델 버전으로 바뀝니다.

### ④ curl로 확인

```bash
./scripts/demo-curl.sh            # 주요 시나리오 12개를 한 번에 확인
```

```bash
# 개인화 추천
curl "localhost:8080/v1/recommendations?userId=1&slot=shop_main&size=10"
# 연관 상품
curl "localhost:8080/v1/items/98/similar?size=10"
# 이벤트 수집 (응답의 modelVersion / experiment.group 을 그대로 실어 보낸다)
curl -X POST localhost:8080/v1/events -H 'Content-Type: application/json' \
     -d '{"userId":1,"itemId":98,"eventType":"purchase","slot":"shop_main","modelVersion":"v20261130-111506","experimentGroup":"treatment"}'
# 운영
curl localhost:8080/admin/model          # 서빙 중인 버전 / DB 포인터 / 버전 이력
curl localhost:8080/admin/stats          # 요청 수, fallback 비율, 서킷 상태
curl localhost:8080/admin/cache          # 캐시 적중률
curl "localhost:8080/admin/experiment?userId=1"
curl -X POST localhost:8080/admin/model/refresh
curl -X POST "localhost:8080/admin/chaos?failureRate=1.0"   # 장애 주입 → 서킷 OPEN → fallback
curl -X POST "localhost:8080/admin/chaos?failureRate=0"     # 해제
curl localhost:8080/actuator/health
curl localhost:8080/actuator/prometheus | grep recsys_
```

응답 예시 (일부):

```json
{
  "requestId": "9c455881-...",
  "userId": 1, "slot": "shop_main",
  "modelVersion": "v20261130-111506",
  "experiment": {"experiment": "rec-algo-v1", "group": "treatment", "algorithm": "item_cf", "bucket": 86},
  "fallback": false,
  "items": [
    {"itemId": 98, "name": "눈꽃 코스튬 020", "category": "COSTUME", "price": 41200, "score": 2.8578, "source": "item_cf"},
    {"itemId": 126, "name": "눈꽃 코스튬 027", "category": "COSTUME", "price": 37300, "score": 2.8088, "source": "item_cf"}
  ],
  "servedAt": "2026-11-30T02:15:18Z"
}
```

### ④-2 샘플 상점(sample-shop)으로 보기

```bash
cd sample-shop && ./gradlew bootRun      # http://localhost:8070 (Windows 브라우저에서 열어도 됨)
```
유저를 골라 상점에 들어가면 추천 카드와 디버그 패널(모델 버전, 실험군, fallback, 재랭킹, 캠페인)이 보입니다. A/B 화면(`#/ab`)에서 시뮬레이터를 돌리면 이벤트가 recommend-api로 흘러가고, 다음 파이프라인 실행의 학습 데이터가 됩니다.

포트 정리: sample-shop **8070** / recommend-api **8080** / admin-console **8081** / model-server **8090**

### ⑤ 운영 콘솔로 추천 조정하기 (curl)

변경 API는 모두 `X-Admin-User` 헤더(작업자)가 필요하고 감사 로그에 남습니다. 수정할 때는 조회할 때 받은 `version`을 같이 보냅니다(낙관적 락). 그 사이 다른 사람이 고쳤다면 409가 납니다.

```bash
A=localhost:8081; H='-H Content-Type:application/json -H X-Admin-User:alice'
# 캠페인: 상점 메인 1위에 상품 5 고정, 3위에 218 고정, 98 제외 (5초 안에 추천에 반영)
curl $H -X POST $A/api/campaigns -d '{"name":"겨울 기획전","slotId":"shop_main","startAt":"2026-11-01T00:00:00","endAt":"2026-12-31T23:59:59",
  "priority":10,"items":[{"itemId":5,"action":"PIN","pinPosition":1},{"itemId":218,"action":"PIN","pinPosition":3},{"itemId":98,"action":"BLOCK"}]}'
curl "$A/api/campaigns?status=ACTIVE&itemId=98"          # MyBatis 검색 (상태·상품 역검색·액션별 개수)
curl -X POST "$A/api/campaigns/1/disable?version=0" -H X-Admin-User:alice   # 긴급 중단
curl $A/api/slots                                         # 슬롯 (전략, 노출 개수, 다양성, 재랭킹, 빈도 제한)
curl $A/api/experiments                                   # 실험 (DRAFT → RUNNING → STOPPED)
curl $A/api/models                                        # 모델 버전 + 오프라인 지표
curl -X POST $A/api/models/rollback -H X-Admin-User:alice # 직전 버전으로 롤백
curl "$A/api/audit-logs?actor=alice"                      # 감사 로그
curl $A/api/stats/slots                                   # 슬롯별 활성 캠페인/고정/제외 개수
curl -i $A/internal/serving-config                        # recommend-api 가 읽는 설정 스냅샷 (ETag)
# recommend-api 쪽에서 확인
curl localhost:8080/admin/serving-config                  # 지금 적용 중인 설정
curl "localhost:8080/admin/realtime?userId=1"             # Redis: 최근 행동, 오늘 노출 횟수
```

모델 서버 장애를 재현해 보려면 model-server를 끄거나(`Ctrl+C`), 지연을 주입합니다: `curl -X POST localhost:8090/admin/chaos -H 'Content-Type: application/json' -d '{"latencyMs":300}'`.
추천 응답의 `rerank.reason`이 `TIMEOUT`/`UNAVAILABLE`, 이어서 `CIRCUIT_OPEN`으로 바뀌고, 상품 목록은 배치 순서 그대로 나갑니다.

### ⑥ 피드백 루프 돌려보기

API로 이벤트를 몇 개 보낸 뒤(파일 `data/raw/api-events/*.jsonl`), API를 켜 둔 채로 다음을 실행합니다.

```bash
./gradlew :pipeline:bootRun --args='ingest transform train evaluate publish'
```

ingest 로그에 `그중 API 수집 N건`이 찍히고, API 로그에는 `모델 버전 전환: A → B`가 나옵니다.
`generate`는 합성 로그만 다시 만들고, API가 수집한 파일은 건드리지 않습니다.

## 4. 데이터 위치 (`data/`, git 제외)

| 경로 | 내용 |
|---|---|
| `data/raw/users`, `items`, `events/events_YYYY-MM-DD.csv` | 합성 "게임 서버 로그" (일자별 파일) |
| `data/raw/api-events/events-YYYY-MM-DD.jsonl` | API가 수집한 이벤트 |
| `data/warehouse/warehouse.duckdb` | 웨어하우스 (`raw`, `stg`, `feat`, `model` 스키마) |
| `data/serving/recsys.mv.db` | 서빙 DB (H2). 운영 콘솔 테이블도 여기 있습니다 |
| `data/models/<버전>/bpr_mf.json`, `data/models/CURRENT` | model-server가 읽는 모델 파일 (BPR 유저·상품 벡터) |
| `data/reports/evaluation.md`, `.json` | 오프라인 평가 결과 |
| `data/logs/recommend-api.log` | API 구조화 로그 (JSON, logstash 형식) |

웨어하우스를 직접 들여다보려면 DuckDB CLI(`duckdb data/warehouse/warehouse.duckdb`)를 씁니다. 파이프라인이 실행 중일 때는 파일이 잠겨 있습니다.

## 5. docker compose (MySQL, Redis, Airflow, Prometheus, Grafana)

```bash
docker compose up -d mysql redis                   # 서빙 DB + Redis
docker compose --profile monitoring up -d          # Prometheus :9090, Grafana :3000 (admin/admin, "추천 서빙 개요" 대시보드 자동 등록)
docker compose --profile airflow up -d --build     # Airflow :8088 + 메타 DB PostgreSQL. 계정 admin/admin 은 이미지 entrypoint 가 _AIRFLOW_WWW_USER_CREATE=true 로 만든다 (Docker 미검증, 안 되면 docker compose logs airflow)
docker compose --profile model-server up -d        # model-server 를 컨테이너로 (uv.lock 필요)

./gradlew :pipeline:bootRun --args='all --spring.profiles.active=mysql'
./gradlew :admin-console:bootRun --args='--spring.profiles.active=mysql'
./gradlew :recommend-api:bootRun --args='--spring.profiles.active=mysql'    # 내장 Redis 대신 compose Redis
```

Airflow에서는 `recommendation_pipeline` DAG를 켭니다. 먼저 `./gradlew :pipeline:bootJar`로 jar를 만들어 두세요.

이 개발 환경에는 Docker가 없어서 compose, MySQL, Airflow, Grafana는 실행해 보지 못했습니다. DDL과 SQL은 MySQL 8 문법(`ON DUPLICATE KEY UPDATE`, 예약어 회피 등)에 맞춰 두었습니다.

## 6. 주요 설정

| 설정 | 위치 | 기본값 |
|---|---|---|
| 데이터 규모, seed, 기간 | `pipeline.generate.*` | 유저 2000 / 상품 300 / 90일 / seed 42 |
| 평가 기간, implicit 가중치, 감쇠 | `pipeline.transform.*` | 마지막 14일, 클릭 1 / 구매 5, 30일 |
| 모델 하이퍼파라미터 | `pipeline.train.*` | 후보 50, CF shrinkage 10, MF 32차원 30 epoch |
| 배포 게이트 | `pipeline.publish.*` | item_cf NDCG@10 ≥ 0.02 그리고 인기도 이상 |
| A/B 그룹 (기본값) | `recsys.experiment.groups` | control=popularity 0–49, treatment=item_cf 50–99. 운영 콘솔에 RUNNING 실험이 있으면 그것이 우선 |
| 지면 정책 (기본값) | `recsys.slots.*` | 운영 콘솔 슬롯 설정을 받기 전까지만 사용 |
| 서킷브레이커 | `resilience4j.circuitbreaker.instances.servingDb` | 20건 중 50% 실패 또는 80% 느림(>300ms) → 10초 OPEN |
| 운영 콘솔 연동 | `recsys.admin-console.*` | 5초 폴링(ETag), 타임아웃 1초 |
| 모델 서버 연동 | `recsys.model-server.*`, 서킷 `modelServer` | 타임아웃 100ms, 후보 상위 50개, 10건 중 50% 실패 → 5초 OPEN |
| Redis | `recsys.redis.*`, `spring.data.redis.*` | 내장 Redis, 명령 타임아웃 200ms, 최근 행동 20개/24h, L2 TTL 10분 |
| 모델 서버 가중치 | 환경 변수 `WEIGHT_BATCH/SESSION/USER` | 0.5 / 0.3 / 0.2 |

## 7. 문제 해결

- **`Database may be already in use`** (DuckDB): 파이프라인 두 개가 동시에 돌고 있습니다. DuckDB 파일은 한 번에 한 프로세스만 쓸 수 있습니다.
- **API 시작 로그에 "활성 모델 버전이 없습니다"**: 파이프라인 `publish`를 아직 실행하지 않은 상태입니다. 이때 API는 빈 결과(`fallbackReason=NO_ACTIVE_MODEL`)를 반환하고, health는 `OUT_OF_SERVICE`입니다.
- **처음부터 다시 하기**: API와 admin-console을 끄고 `rm -rf data` 후 `--args='all'`로 다시 실행합니다. (운영 콘솔 데이터도 같은 H2 파일에 있어 함께 지워집니다)
- **내장 Redis가 안 뜸** (`내장 Redis 를 띄우지 못했습니다`): 6379 포트를 다른 Redis가 쓰고 있으면 그 Redis를 그대로 씁니다. Redis가 아예 없으면 Redis 기능만 생략되고(fail-open) 추천은 나갑니다.
- **`rerank.reason=UNAVAILABLE`**: model-server가 꺼져 있습니다. 정상 동작(fallback)입니다.

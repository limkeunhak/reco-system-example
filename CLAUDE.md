# CLAUDE.md

게임 상점 상품 추천 시스템을 **처음부터 끝까지 로컬에서 돌려 보며 배우기 위한 학습용 저장소**다.
읽는 사람은 추천 시스템을 처음 배우는 Java/Spring 백엔드 개발자다. 코드는 "읽으며 배우는" 용도라서
과하게 추상화하지 않고, 핵심 지점마다 한국어 주석으로 **왜 이렇게 하는지**를 적어 두었다. 이 원칙을 유지한다.

사람용 안내는 `README.md`(설치·실행)와 `docs/LEARNING.md`(개념)다. 이 파일은 작업하는 에이전트용 요약이다.

## 구조

| 경로 | 언어 / 기술 | 포트 | 역할 |
|---|---|---|---|
| `pipeline/` | Java 21, Spring Boot CLI, DuckDB | - | 배치: generate → ingest → transform → train → evaluate → publish (+ rollback) |
| `recommend-api/` | Java 21, Spring Boot 3.5, Caffeine, Resilience4j, Redis | 8080 | 추천 서빙, 이벤트 수집(`/v1/events`, `/v1/events/batch`), 운영 지표 |
| `admin-console/` | Kotlin 2.3, Spring Boot 3.5, JPA + MyBatis | 8081 | 운영 콘솔 백엔드: 슬롯, 캠페인(PIN/BOOST/BLOCK), 실험, 모델 버전, 감사 로그 |
| `model-server/` | Python 3.13, FastAPI, uv | 8090 | 실시간 재랭킹 (BPR 벡터 + 최근 행동) |
| `sample-shop/` | Java 21, Spring Boot, **독립 Gradle 프로젝트** | 8070 | 게임 서버 역할 BFF + 웹 상점, 트래픽 시뮬레이터, A/B 화면 |
| `db/` | SQL | - | 서빙 DB 스키마와 운영 콘솔 시드 |
| `airflow/`, `ops/`, `docker-compose.yml` | Airflow DAG, Prometheus, Grafana | - | 파일만 있음. Docker가 없어 실행 검증은 안 됨 |
| `scripts/` | bash | - | `demo-curl.sh`(1단계 시나리오), `demo-phase2.sh`(캠페인·재랭킹 장애) |
| `data/` | 생성물 (git 제외) | - | 원천 로그, DuckDB 웨어하우스, H2 서빙 DB, 모델 파일 |

로컬 대체: MySQL → **H2(MySQL 모드)**, Snowflake → **DuckDB**, Redis → **내장 Redis**(recommend-api가 6379에 띄움).
실제 MySQL·Redis용 `mysql` 프로필과 `docker-compose.yml`이 있다.

## 환경 (WSL, sudo·Docker 없음)

- JDK 21: `~/.local/jdk/current`. 셸에 없으면 `export JAVA_HOME=~/.local/jdk/current PATH=$JAVA_HOME/bin:$PATH`
- uv / Python 3.13: `~/.local/bin/uv`. **절대 경로로 실행**한다. WSL PATH에 공백이 든 Windows 경로가 섞여 있어 `env PATH=...` 식으로 넘기면 깨진다.
- 설치 방법은 `README.md` 1장.

## 빌드·테스트 (작업 후 세 개 모두 통과해야 한다)

```bash
./gradlew build                                   # pipeline, recommend-api, admin-console
(cd sample-shop && ./gradlew build)               # 별도 프로젝트. 루트 빌드에 포함되지 않는다
(cd model-server && ~/.local/bin/uv run pytest)
```

2026-11-30 기준: pipeline 15, recommend-api 50, admin-console 20, sample-shop 49, pytest 18개.

## 실행 순서

```bash
java -jar pipeline/build/libs/pipeline-0.1.0.jar all          # 또는 ./gradlew :pipeline:bootRun --args='all'
(cd model-server && ~/.local/bin/uv run uvicorn app.main:app --port 8090) &
java -jar admin-console/build/libs/admin-console-0.1.0.jar &
java -jar recommend-api/build/libs/recommend-api-0.1.0.jar &  # 내장 Redis 6379 포함, 워밍업 후 ready
(cd sample-shop && java -jar build/libs/sample-shop-0.1.0.jar) &   # http://localhost:8070
```

- 처음부터 다시 하려면 `rm -rf data sample-shop/data` (sample-shop/data는 상점 자체의 이벤트 기록)
- 띄운 서버는 작업이 끝나면 끈다: 8070, 8080, 8081, 8090 (6379는 recommend-api와 같이 내려간다)
- 파이프라인 단계는 개별 실행 가능: `java -jar pipeline.jar ingest transform train evaluate publish`, `rollback`
- 분할 기준 시각은 `--pipeline.transform.as-of`. 기본값이 실행 시각이라 재현하려면 고정한다.

## 지켜야 할 것

- **고친 것마다 회귀 테스트**를 붙인다. 이 저장소의 리뷰 반영은 전부 그렇게 했다.
- 동작을 바꾸면 **문서도 같이** 고친다. 문서와 코드 불일치는 리뷰에서 매번 지적된 항목이다.
  관련 문서: `README.md`, `docs/LEARNING.md`(개념 → 파일 매핑 표 포함), `docs/EXERCISES.md`, `sample-shop/README.md`.
- `docs/ARCHITECTURE.md`와 `docs/architecture.html`은 **같은 내용의 두 판**이다. 한쪽을 고치면 다른 쪽도 고친다.
- 장애 대응의 기본 방향은 **fail-open + 관측**: 의존성이 죽어도 추천은 나가야 하지만, 조용히 삼키지 말고 로그·메트릭(`recsys_fail_open_total` 등)을 남긴다.
- 실험 해석을 오염시키지 않는다: fallback 사유(`FallbackReason`)를 정확히 구분하고, 기본 진열·워밍업 같은 트래픽이 A/B 집계에 섞이지 않게 한다.
- 서빙 DB 테이블은 소유자가 정해져 있다. `rec_*`, `model_version`, `active_model_version`, `item`, `user_profile`, `user_owned_item`은 pipeline 소유(`db/serving-schema.sql`), `rec_slot`, `campaign*`, `experiment*`, `audit_log`, `admin_lock`은 admin-console 소유(`db/admin-schema.sql`). admin-console은 pipeline 소유 테이블을 MyBatis로만 다룬다.
- 스키마 마이그레이션 도구가 없다(`CREATE TABLE IF NOT EXISTS`). 기존 테이블을 바꾸면 `rm -rf data` 후 다시 만들어야 반영된다.

## 문서 안내

| 문서 | 내용 |
|---|---|
| `README.md` | 설치, 실행, curl 예시, 설정, 문제 해결 |
| `docs/LEARNING.md` | 추천 시스템 개념 설명과 각 개념이 구현된 파일 위치 |
| `docs/ARCHITECTURE.md` / `docs/architecture.html` | 전체 흐름 다이어그램(Mermaid), 실제로 돌려 본 결과 |
| `docs/EXERCISES.md` | 직접 해볼 실습 과제 |
| `docs/DEV_REPORT.md` | 단계별 개발 기록: 만든 것, 검증 명령과 출력, **알려진 한계** |
| `sample-shop/README.md` | 샘플 상점 구조, 이벤트 설계, 2차 fallback, 시뮬레이터 |
| `docs/TASK*.md` | 단계별 작업 명세(1단계, 2단계, 샘플 상점, 3단계). **개발 이력**이지 현재 지시가 아니다 |
| `docs/REVIEW_TASK.md`, `docs/REVIEW_PHASE*.md` | 코드 리뷰 요청서와 리뷰 결과(반영 완료). 이력 |

## 개발 이력 요약

1. 1단계: pipeline + recommend-api (인기도, Item CF, BPR, 오프라인 평가, 버전 전환, fallback, A/B)
2. 2단계: admin-console(Kotlin), model-server(FastAPI), Redis, Airflow·Grafana 파일
3. 샘플 상점(sample-shop) 추가
4. 3단계: 1단계 리뷰 반영(`docs/REVIEW_PHASE1.md`) + sample-shop 연동 + 처음부터 끝까지 확인
5. 4단계: 2·3단계 리뷰 반영(`docs/REVIEW_PHASE23.md`)
6. 5단계: 데이터를 비우고 최종 E2E 확인

남은 한계는 `docs/DEV_REPORT.md`의 각 단계 "알려진 한계"에 정리돼 있다. 새 작업을 고를 때 먼저 본다.

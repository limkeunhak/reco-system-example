# 작업 명세 2단계: 실무형 스택으로 확장하기

1단계(`docs/TASK.md`) 결과물 위에 이어서 작업한다. 1단계 코드는 필요한 만큼만 고치고, 동작과 테스트는 깨지지 않게 유지한다.

## 배경
1단계는 추천 API와 배치 파이프라인의 뼈대였다. 2단계는 실무 추천 백엔드에서 흔히 만나는 구성 요소를 더해 학습 범위를 넓힌다.
- 다룰 업무: 추천 API 서버와 **모델 서빙 백엔드**, 추천 운영용 데이터 파이프라인, **추천 운영 콘솔/백오피스 백엔드**
- 관점: 추천 모델만 주는 게 아니라 **유저의 게임 내 상태 + 게임 운영팀의 목적**(기간 한정 상품 노출 등)을 함께 반영하고, 성과 측정·개선까지 이어지는 흐름
- 가정한 스택: Kotlin, Spring Boot 3.5, Java 21+, JPA, MyBatis / Python, FastAPI (모델 서빙) /
  MySQL, PostgreSQL, Redis, Snowflake / Grafana / Airflow

## 환경 제약
- Docker, gcc, pip, sudo 없음. Python 3.14는 있지만 pip이 없다.
  - Python: `uv`를 사용자 영역(~/.local/bin)에 설치하고 `uv`로 Python 3.13 + 가상환경 구성을 권장.
  - Redis: 로컬 실행 방법을 직접 판단한다(예: 테스트·로컬용 임베디드 Redis 라이브러리, 또는 Redis 바이너리를 사용자 영역에 준비).
    어렵다면 Redis 의존 부분을 프로필로 분리하고 로컬 기본값은 대체 구현으로 두되, 그 사실을 문서에 명확히 적는다.
- Airflow, Grafana, PostgreSQL은 로컬 실행이 어려우므로 **파일로 작성 + docker-compose에 추가 + 실행 방법 문서화**까지만 해도 된다.
- 이 폴더 밖은 사용자 영역 도구 설치(JDK, uv, Python) 외에는 건드리지 않는다.

## 추가할 것

### A. `admin-console` 모듈 — 추천 운영 콘솔 백엔드 (**Kotlin**, Spring Boot 3.5)
게임팀 운영자가 추천을 "운영 목적"에 맞게 조정하는 백오피스 API. 화면(프론트엔드)은 만들지 않는다.
- 도메인 (예시, 판단해서 조정 가능):
  - **추천 슬롯(Slot)**: 상점 메인, 결제 직후, 이벤트 탭 등. 슬롯별 노출 개수, 사용할 모델/전략, 다양성 정책
  - **캠페인/운영 정책**: 기간 한정으로 특정 상품 **고정 노출(pin)**, **부스팅**(점수 가중), **제외(blocklist)**, 대상 유저 조건(레벨·결제 등급 등)
  - **실험(Experiment)**: A/B 실험 정의, 트래픽 비율, 상태(초안/진행/종료)
  - **모델 버전 관리**: 버전 목록, 오프라인 평가 지표 조회, 활성 버전 전환·롤백 (pipeline이 만든 버전 테이블 활용)
  - **변경 이력(감사 로그)**: 누가 언제 무엇을 바꿨는지
- 기술: Kotlin 2.x, **JPA**(단순 CRUD·엔티티 관계), **MyBatis**(목록 검색·통계 같은 복잡한 조회 쿼리). 둘을 언제 쓰는지 주석·문서로 설명.
  Bean Validation, 페이지네이션, 낙관적 락(동시 수정 충돌), 일관된 에러 응답.
- DB: 서빙 DB와 같은 H2(MySQL 모드) 기본, `mysql` 프로필 제공. PostgreSQL 프로필도 있으면 좋다(선택).
- **recommend-api 연동**: recommend-api가 슬롯 설정과 캠페인 정책(pin/boost/blocklist)을 읽어서 추천 결과에 반영하게 한다.
  설정 변경이 서버 재시작 없이 반영되는 구조(주기적 갱신 또는 캐시 무효화).
- 테스트: 서비스 로직 단위 테스트 + API 통합 테스트.

### B. `model-server` — Python FastAPI 모델 서빙
- Python 3.13 + FastAPI. 실시간으로 계산하는 것이 의미 있는 부분을 맡는다. 예:
  - 유저의 **최근 행동(세션 내 최근 조회·구매 상품)** 을 입력받아 실시간 재랭킹 점수 계산
  - 또는 학습된 모델 파일(임베딩/유사도)을 로드해 점수 계산
- 엔드포인트: `POST /v1/score` (또는 `/rerank`), `GET /health`, 모델 버전 정보. 모델 파일 핫 리로드.
- **recommend-api → model-server 호출**: HTTP 클라이언트 + 타임아웃(예: 50~100ms) + 서킷브레이커 + 실패 시 배치 결과로 fallback.
  "모델 서버가 죽어도 추천은 나간다"를 실제로 시연할 수 있게.
- pipeline의 train 단계가 model-server가 읽을 모델 파일(버전 포함)을 내보내도록 연결.
- pytest 테스트, 실행 방법을 README에.

### C. Redis
- recommend-api에서 의미 있는 곳에 적용: 예) 유저 최근 행동(실시간 피처), 분산 캐시(로컬 캐시 앞단 2계층), 노출 빈도 제한(같은 상품 하루 N회 이상 노출 금지).
- 왜 로컬 캐시만으로 부족한지(서버 여러 대, 실시간 피처)를 문서에 설명.

### D. Airflow DAG 와 Grafana 대시보드 (파일로)
- `airflow/dags/recommendation_pipeline.py`: generate 제외한 ingest → transform → train → evaluate → publish를 태스크로.
  재시도, 실패 알림 자리, 의존성, 스케줄, 백필 개념을 주석으로 설명. Snowflake에서라면 어떤 Operator를 쓰는지도.
- `ops/grafana/` 대시보드 JSON: 요청 수, p95/p99 지연, fallback 비율, 모델 서버 에러율, 캐시 적중률.
- `docker-compose.yml`에 MySQL, Redis, (선택) PostgreSQL, Airflow, Prometheus, Grafana 추가.

### E. 문서 갱신
- `README.md`: 새 모듈과 실행 순서 반영
- `docs/LEARNING.md`: 운영 콘솔(운영 목적 반영), 모델 서빙 분리 이유, Redis, Airflow 섹션 추가와 코드 위치 매핑
- `docs/EXERCISES.md`: 2단계 관련 실습 추가 (예: 새 캠페인 정책 유형 추가, 모델 서버 장애 재현, MyBatis 통계 쿼리 추가)
- `docs/ARCHITECTURE.md`와 `docs/architecture.html`은 **수정하지 않는다** (메인 세션이 따로 갱신한다). 대신 바뀐 구조 요약을 DEV_REPORT에 적는다.

## 완료 기준
- `./gradlew build` 통과 (Kotlin 모듈 포함), model-server pytest 통과
- 파이프라인 실행 → model-server 기동 → admin-console 기동 → recommend-api 기동 → curl로
  ① 캠페인 pin/blocklist가 추천에 반영되는 것, ② model-server를 끄면 fallback으로 응답이 나가는 것을 확인
- `docs/DEV_REPORT.md`에 2단계 섹션 추가: 만든 것, 검증 결과(명령과 출력), 알려진 한계

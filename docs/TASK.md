# 작업 명세: 게임 상품 추천 시스템 학습용 샘플 프로젝트

## 배경
추천 시스템을 처음 배우는 Java/Spring 백엔드 개발자를 위한 학습용 저장소다.
게임 상품 추천 백엔드에서 흔히 쓰는 스택(Java, Spring, MySQL, Snowflake)을 가정하고, 게임에 안정적인 추천 API 제공,
데이터 파이프라인 구성, 모델 서빙과 운영의 전 과정을 **작게, 로컬에서 끝까지 돌려볼 수 있게** 만든다.
코드는 읽으며 배우는 용도이므로 과하게 추상화하지 말고, 핵심 지점에 한국어 주석으로 "왜 이렇게 하는지"를 적는다.

## 환경 제약 (중요)
- 이 WSL에는 Java와 Docker가 없다. sudo 없이 사용자 영역에 JDK 21을 설치한다(예: SDKMAN, 또는 Temurin tarball을 ~/.local/jdk에).
  설치 방법을 README에 적는다.
- Gradle Wrapper 사용 (Kotlin DSL 또는 Groovy 무관). Java 21, Spring Boot 3.x.
- MySQL 대신: 기본 프로필은 **H2 (MODE=MySQL)**. 실제 MySQL용 `application-mysql.yml`과 `docker-compose.yml`도 제공(실행은 못 해도 됨).
- Snowflake 대신: **DuckDB (JDBC)** 파일을 "데이터 웨어하우스"로 쓴다. SQL은 Snowflake에서도 거의 그대로 돌 수 있는 표준 SQL로 작성하고,
  Snowflake라면 어떻게 다른지(Stage/COPY INTO, Task, Warehouse 크기 등)를 주석·문서로 설명한다.

## 도메인
게임 내 상점 상품 추천. 합성 데이터:
- 유저 ~2,000명 (레벨, 가입일, 결제 등급 등 몇 개 속성)
- 상품 ~300개 (카테고리: 코스튬/무기강화/패키지/소모품 등, 가격, 판매 상태)
- 이벤트 ~20만 건 (노출 impression, 클릭 click, 구매 purchase, 타임스탬프). 카테고리 선호 같은 잠재 패턴을 넣어서 추천이 실제로 의미 있게 학습되게 한다.

## 구성 (Gradle 멀티모듈)
### 1. `pipeline` — 배치 데이터 파이프라인 + 모델 학습 (Spring Boot CLI 앱 또는 Spring Batch)
단계를 명확히 나누고 각 단계를 개별 실행할 수 있게 한다:
1. **generate**: 합성 원천 로그 생성 (CSV/JSON 파일 = "게임 서버 로그"를 흉내)
2. **ingest**: 원천 파일 → DuckDB raw 테이블 적재 (Snowflake의 Stage + COPY INTO 역할)
3. **transform**: SQL로 정제·집계 → 피처/학습 테이블 (유저-상품 상호작용 점수, 상품 인기도 등). 시간 기준 train/test 분할.
4. **train**: 최소 두 가지 모델
   - 인기도 기반 (베이스라인, cold-start fallback)
   - Item-based 협업 필터링 (상품 간 코사인 유사도 / 공동구매)
   - (선택) 간단한 행렬분해(ALS 또는 SGD)를 Java로 직접 구현
5. **evaluate**: 오프라인 평가 Precision@K, Recall@K, NDCG@K, Coverage. 모델별 비교 결과를 표로 출력하고 파일로 저장.
6. **publish**: 학습 결과(유저별 Top-N 후보, 상품 유사도, 인기 목록)를 서빙 DB(MySQL/H2)에 **모델 버전과 함께** 적재하고,
   검증 통과 시 `active_model_version`을 전환(블루/그린처럼 원자적 전환). 검증 실패 시 이전 버전 유지.
- 파이프라인 전체 실행 커맨드 하나(`./gradlew :pipeline:bootRun --args='all'` 등)와 실행 시간·건수 로그.

### 2. `recommend-api` — 추천 서빙 API (Spring Boot Web)
- `GET /v1/recommendations?userId=&slot=shop_main&size=10` : 응답에 items, 모델 버전, 실험 그룹, requestId, fallback 여부 포함
- `GET /v1/items/{itemId}/similar?size=10` : 연관 상품
- `POST /v1/events` : 노출/클릭/구매 이벤트 수집 (파일 또는 DB에 적재 → 다음 파이프라인 입력이 되는 피드백 루프)
- 서빙 로직 단계: 후보 조회 → 비즈니스 필터(이미 보유/구매한 1회성 상품, 판매중지, 노출 정책) → 재정렬/다양성(카테고리 편중 완화) → 부족분 인기도 fallback
- 안정성: Caffeine 로컬 캐시, DB 조회 타임아웃, Resilience4j 서킷브레이커 + fallback, 입력 검증, 일관된 에러 응답
- A/B 테스트: userId 해시 기반 버킷팅으로 실험군(예: CF vs 인기도) 분리, 응답·로그에 기록
- 모델 버전 핫스왑: 서버 재시작 없이 `active_model_version` 변경을 주기적으로 감지해 캐시 무효화
- 운영: Spring Actuator(health, metrics, prometheus), Micrometer 커스텀 메트릭(요청 수, fallback 비율, 지연), 구조화 로그
- `GET /admin/...` 간단한 운영용 엔드포인트(현재 모델 버전, 캐시 통계) 정도

### 3. 테스트
- 평가 지표 계산, 필터/fallback 로직, 버킷팅에 대한 단위 테스트
- API 통합 테스트(@SpringBootTest + H2)
- `./gradlew build`가 통과해야 한다.

### 4. 문서 (한국어)
- `README.md`: 설치(JDK), 실행 순서(파이프라인 → API → curl 예시), 구조도
- `docs/LEARNING.md`: 추천 시스템 학습 가이드. 개념(후보생성/랭킹/필터링, CF, cold start, implicit feedback, 오프라인 평가 vs 온라인 A/B,
  피처/학습 데이터 누수, 모델 버전 관리, 서빙 안정성)을 설명하고 **각 개념이 이 프로젝트의 어느 파일에 구현돼 있는지** 매핑.
  실무(Snowflake, Airflow 같은 스케줄러, 피처스토어, 실시간 추천, 대규모 서빙)와의 차이와 다음에 공부할 것도 정리.
- `docs/EXERCISES.md`: 직접 해볼 실습 과제 5~8개 (예: 새 필터 추가, 새 모델 추가 후 평가 비교, 장애 상황 재현)

## 진행 방식
- 이 저장소 루트 안에서 자유롭게 파일을 만들고 수정해도 된다. 이 폴더 밖은 JDK 설치 외에는 건드리지 않는다.
- git init 해도 되지만 원격 push는 하지 않는다.
- 끝까지 직접 빌드·테스트하고, 파이프라인 전체 실행 → API 기동 → curl로 추천 응답 확인까지 검증한다.
- 완료 시 `docs/DEV_REPORT.md`에 만든 것, 검증 결과(테스트 결과, 평가 지표 표, curl 응답 예), 알려진 한계를 적는다.
- 나중에 별도 리뷰어(Gemini)가 리뷰하고 그 피드백을 반영하는 요청이 올 수 있다.

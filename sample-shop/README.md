# sample-shop — 추천 API를 쓰는 샘플 게임 상점

`recommend-api`(8080)의 추천을 **실제로 소비하는 쪽**입니다. 게임 서버(BFF) 역할과 간단한 웹 상점 화면을 함께 담았습니다.
추천 응답이 화면에 어떻게 쓰이는지, 그리고 노출·클릭·구매 이벤트가 어떻게 추천 시스템으로 돌아가는지 눈으로 확인할 수 있습니다.

- 스택: Spring Boot 3.5, Java 21, 포트 **8070** (8090은 model-server가 씁니다. 포트: sample-shop 8070 / recommend-api 8080 / admin-console 8081 / model-server 8090). 프론트는 정적 HTML·CSS·바닐라 JS로 만들어 빌드 도구가 필요 없습니다.
- 루트 Gradle 빌드에 포함되지 않는 **독립 Gradle 프로젝트**입니다. 자체 `settings.gradle.kts`와 Gradle Wrapper를 씁니다.
- recommend-api와는 코드나 빌드로 엮이지 않고 **HTTP 계약으로만** 연결됩니다. 실제 게임 서버와 추천 서버의 관계를 그대로 따랐습니다.

## 1. 실행 방법

```bash
export JAVA_HOME=$HOME/.local/jdk/current PATH=$JAVA_HOME/bin:$PATH
cd sample-shop
./gradlew build          # 컴파일 + 테스트 49개
./gradlew bootRun        # http://localhost:8070
# 또는: java -jar build/libs/sample-shop-0.1.0.jar
```

recommend-api 없이도 뜹니다. 이때 상점은 "추천 서버 응답 없음" 배너와 함께 기본 진열을 보여 줍니다.
추천을 실제로 받으려면 루트에서 파이프라인과 recommend-api를 먼저 실행합니다(루트 `README.md` 참고).

자주 바꾸는 설정(`src/main/resources/application.yml`, `--shop.xxx=...`로 덮어쓸 수 있음):

| 설정 | 기본값 | 의미 |
|---|---|---|
| `shop.recommend-api.base-url` | `http://localhost:8080` | 추천 서버 주소 |
| `shop.recommend-api.connect-timeout` / `read-timeout` | `200ms` / `300ms` | 추천 호출 타임아웃(짧게) |
| `shop.recommend-api.event-timeout` | `1s` | 이벤트 전송 타임아웃(백그라운드라 조금 더 길게) |
| `shop.default-display.<slot>` | 상품 id 목록 | 게임 서버 기본 진열(2차 fallback) |
| `shop.events.local-log` | `data/events.jsonl` | sample-shop 자체 이벤트 기록. 재시작하면 다시 읽음 |
| `shop.events.include-position` | `true` | recommend-api로 보낼 때 `position` 포함 여부. `source`(카드를 고른 로직)는 항상 보냄 |
| `shop.catalog.file` | `../data/raw/items/items.csv` | 상품 마스터 CSV. 파이프라인이 만든 **현재** 상품 목록을 쓰고, 파일이 바뀌면 `shop.catalog.reload-interval`(30초)마다 다시 읽음. 파일이 없으면 내장 스냅샷 |
| `shop.simulator.history-dir` | `../data/raw/events` | 시뮬레이터가 선호 카테고리를 추정할 과거 행동 로그 |

## 2. 화면

| 화면 | 주소 | 내용 |
|---|---|---|
| 유저 선택 | `#/` | 로그인 흉내. 샘플 유저 4명(레벨·결제 등급이 다름)과 "신규 유저"(id 990001, 학습 데이터에 없음 → cold start). 유저별 상태 초기화 버튼 |
| 상점 메인 | `#/shop/shop_main` | `slot=shop_main` 추천 카드(이름, 카테고리, 가격, 1회성 여부) |
| 소모품 상점 | `#/shop/consumable_shop` | `slot=consumable_shop` |
| 상품 상세 | `#/item/{id}` | 구매 버튼, 귀속 정보(requestId·slot·position), 연관 상품(`/v1/items/{id}/similar`) |
| A/B 결과 · 시뮬레이터 | `#/ab` | 실험군별, 실험군×슬롯별, 카드 source별 노출·클릭·구매·CTR·CVR. control 대비 treatment의 CTR lift와 z 값. 시뮬레이터 실행. 이벤트 전달 큐 상태 |

**디버그 패널**은 학습용이라 기본으로 켜져 있고, 상단 체크박스로 끌 수 있습니다. 다음 내용을 보여 줍니다.
- 상태: 정상 추천 / 1차 fallback(추천 서버 내부) / 2차 fallback(게임 서버 기본 진열)
- requestId, modelVersion, 실험 이름·실험군·알고리즘
- 추천 서버 fallback 여부와 이유, 게임 서버 fallback 여부와 이유, 호출 결과(`OK`/`TIMEOUT`/`CONNECTION_REFUSED`/`HTTP_5XX`…)
- 추천 API 응답 시간(ms), 기본 진열로 채운 카드 수, 보유 상품이라 뺀 카드 수
- 카드마다 표시되는 `source`와 `score`
- (recommend-api 2단계 필드) 실시간 재랭킹 적용 여부와 이유(`CONTROL_GROUP`, `TIMEOUT`, `CIRCUIT_OPEN` …), model-server 버전, 적용된 캠페인 id, 운영 설정 버전(`configVersion`). fallback 사유에는 `SLOT_DISABLED`도 나올 수 있습니다

운영 캠페인의 **고정 노출(PIN)** 카드(`source=campaign_pin`)는 디버그 여부와 상관없이 "📌 기획전 고정" 배지를 답니다.

**구매**하면 게임 서버가 골드를 차감하고 인벤토리에 넣습니다. 1회성 상품(코스튬·탈것·펫 등)은 다음 진열에서 빠지고 재구매도 막힙니다(409 `ALREADY_OWNED`).

## 3. 요청 흐름

```
 브라우저 (게임 클라이언트)            sample-shop (게임 서버/BFF, 8070)                 recommend-api (8080)
 ─────────────────────────           ───────────────────────────────────              ─────────────────────
 GET /api/shop?slot=…  ──X-User-Id──▶ 인증(흉내) → 유저 상태 조회
                                      GET /v1/recommendations?userId&slot&size ─────▶ 실험 배정 → 후보 → 필터
                                        X-Request-Id: shop-…  (timeout 300ms)  ◀───── {requestId, modelVersion,
                                      ① 상품 마스터로 재확인(판매 중? 이미 보유?)          experiment, fallback, items}
                                      ② 부족하면 기본 진열로 채움
                                      ③ position 부여, requestId별 "보여준 것" 기억
 화면 렌더 ◀────────── ShopView ─────
 카드 50% 노출 → impression (모아서 2초마다/10건마다)
 카드 클릭     → click (즉시)
 POST /api/events ───────────────────▶ 중복 제거 → 귀속 정보 채움 → 로컬 기록
                                      → 큐 ── 1초마다 백그라운드 전송 ──────────────▶ POST /v1/events (202)
 POST /api/purchase ─────────────────▶ 골드 차감·보유 추가 → purchase 이벤트 (같은 경로)    → data/raw/api-events/*.jsonl
                                                                                       → 다음 pipeline ingest/학습
```

### 클라이언트가 recommend-api를 직접 부르지 않는 이유
`ShopService` 클래스 주석에도 같은 설명이 있습니다.
1. **인증**: 클라이언트가 userId를 바꿔 넣어 남의 추천을 볼 수 없게 합니다. 게임 서버만 인증된 userId로 호출하고, 추천 서버는 사내망에 둡니다.
2. **유저 상태 결합**: 재화·보유·판매 상태는 게임 서버가 가장 정확히 압니다. 추천 서버의 보유 정보는 이벤트 반영이 늦을 수 있으므로 게임 서버가 최종 보정합니다(방금 산 1회성 상품 제거).
3. **장애 격리**: 추천 서버가 느리거나 죽어도 짧은 타임아웃 뒤 기본 진열로 화면을 그립니다. 클라이언트가 직접 부르면 앱마다 처리가 제각각이고, 고치려면 앱을 업데이트해야 합니다.
4. **계약 변경 흡수**: 추천 응답 형태가 바뀌어도 게임 서버만 고치면 되고, 클라이언트는 다시 배포할 필요가 없습니다.

### API 계약 맞추기
`recommend-api/src/main/java/.../web/RecommendationController`, `EventController`, `web/dto/*`를 읽고 `recapi/RecDtos.java`에 게임 서버용 사본을 두었습니다.
- 모든 DTO에 `@JsonIgnoreProperties(ignoreUnknown = true)`를 붙였고, `spring.jackson.deserialization.fail-on-unknown-properties=false`도 설정했습니다. 2단계에서 필드가 늘어나도 깨지지 않습니다(테스트 응답에 일부러 모르는 필드를 넣어 확인).
- requestId는 게임 서버가 `shop-<uuid>`로 만들어 `X-Request-Id`로 넘깁니다. recommend-api의 `RequestIdFilter`가 이 값을 그대로 이어 씁니다. 추천 서버가 타임아웃으로 응답하지 못해도 양쪽 로그를 같은 id로 찾을 수 있습니다.

## 4. 이벤트 설계

recommend-api `EventRequest`가 받는 필드(`userId, itemId, eventType, slot, requestId, modelVersion, experimentGroup, ts, position, source`)에 맞춰 보냅니다.
이 값들은 recommend-api의 원천 로그(`data/raw/api-events/*.jsonl`)를 거쳐 웨어하우스 `stg.events`의 `request_id, model_version, experiment_group, position, rec_source` 컬럼까지 들어갑니다(루트 3단계).

- **requestId가 필요한 이유**: "이 클릭이 어느 추천 응답에서 나왔나"를 잇는 열쇠입니다. requestId가 있어야 같은 상품이라도 treatment 응답에서 눌렸는지, control 응답에서 눌렸는지, 기본 진열에서 눌렸는지 구분됩니다. 노출 로그와 클릭 로그를 조인해 CTR을 계산할 때도 기준이 됩니다.
- **position이 필요한 이유**: 위에 있는 카드일수록 많이 눌립니다(위치 편향). position 없이 학습하면 모델은 "1번 자리에 자주 놓인 상품이 좋은 상품"이라고 잘못 배웁니다. 오프라인 평가나 IPS 같은 편향 보정에도 필요합니다.
  - position은 게임 서버가 보유 상품을 뺀 **뒤**의 실제 화면 순서이고, 1부터 셉니다.
  - recommend-api가 3단계에서 `position`(1~1000)과 `source`를 받게 됐습니다. 예전에는 알 수 없는 필드로 무시됐습니다. `include-position=false`로 끌 수 있습니다.
  - `ts`는 서버 시각보다 5분 넘게 미래면 recommend-api가 400 `INVALID_TS`로 거절합니다(시계가 틀린 기기 방어). 거절된 이벤트는 "버림"으로 집계됩니다.
- **실험군·모델 버전은 서버가 채웁니다**: 게임 서버는 응답을 줄 때 requestId별로 "누구에게 무엇을 어느 위치에 보여 줬나"(`ServedContext`)를 기억합니다. 클라이언트는 requestId·itemId·position만 보내고, 실험군·모델 버전·source·위치는 서버 기록으로 덮어씁니다. 클라이언트가 값을 빼먹거나 조작해도 귀속이 틀어지지 않고, 다른 유저의 requestId로는 귀속되지 않습니다.
- **impression 배치와 중복 방지**:
  - 클라이언트는 IntersectionObserver로 카드가 50% 이상 보일 때 한 번만 보내고 `unobserve`합니다. 2초마다 또는 10건이 쌓이면 묶어서 보내고, 페이지를 떠날 때는 `fetch keepalive`로 보냅니다.
  - 서버도 `(eventType, requestId, itemId)` 기준으로 한 번 더 중복을 제거합니다(LRU 20만 건). 재전송이나 스크롤 반복으로 CTR이 부풀지 않습니다. 같은 노출에서 여러 번 눌러도 1클릭으로 칩니다. 구매는 중복 제거하지 않습니다(소모품은 여러 번 살 수 있음).
- **비동기 전송** (`EventForwarder`):
  - 요청 스레드는 큐에 넣고 바로 돌아갑니다. 스케줄러가 1초마다 **200건씩 묶어 `POST /v1/events/batch`**로 보냅니다(한 tick에 최대 20배치). 배치 중 일부만 거절되면(모르는 상품, 미래 시각 등) 그 건만 버립니다. 배치 API가 없는(구버전) recommend-api면 404를 보고 단건 `POST /v1/events`로 자동 전환합니다. 예전에는 단건으로 1초에 50건씩 보내서, 시뮬레이터가 몰아 넣을 때 큐가 넘쳐 1,983건이 버려진 적이 있습니다(루트 DEV_REPORT 3단계). 실무에서는 Kafka 같은 수집기를 둡니다.
  - 실패하면 다시 큐에 넣고 이번 flush를 멈춥니다. 죽은 서버를 계속 두드리지 않기 위해서입니다. 같은 이벤트가 3번 실패하면 버리고, 4xx는 다시 보내도 거절되므로 바로 버립니다.
  - 큐(1만 건)가 차면 새 이벤트를 버리고 건수를 셉니다. 게임 동작이 이벤트보다 우선입니다.
  - 전송 성공·대기·실패·버림 건수는 `/api/ops`와 A/B 화면 하단에서 볼 수 있습니다.
- **로컬 기록**: A/B 화면을 위해 메모리와 `data/events.jsonl`에 남기고, 재시작하면 다시 읽습니다.

## 5. 두 겹의 fallback

| | 1차 fallback (recommend-api 내부) | 2차 fallback (sample-shop, 이 프로젝트) |
|---|---|---|
| 언제 | 추천 서버는 응답하지만 개인화 결과가 없거나 부족할 때: cold start(`NO_CANDIDATES`), 서킷 OPEN, DB 오류, 모델 없음 | 추천 서버가 **응답하지 못할 때**: 연결 거부, 300ms 타임아웃, 5xx, 응답 파싱 실패, 빈 목록(`EMPTY_RESPONSE`) |
| 무엇으로 | 인기도 목록(서빙 DB) | 설정의 고정 진열 목록(`shop.default-display`) + 게임 서버 상품 마스터. 추천 서버나 DB에 전혀 의존하지 않음 |
| 화면 | 노란 배너 "추천 서버 내부 fallback", 디버그 `recFallbackReason` | 빨간 배너 **"추천 서버 응답 없음 — 게임 서버 기본 진열을 보여줍니다"**, 카드 source `bff_default` |
| A/B 집계 | 실험군(control/treatment)에 그대로 귀속 | 실험군을 모르므로 `(none)`으로 따로 집계. control/treatment에 섞으면 장애가 알고리즘 성능 하락처럼 보임 |

1차 방어선은 추천 서버가 살아 있어야 작동합니다. 추천 서버 프로세스가 죽거나 네트워크가 막히면 아무 소용이 없으므로, 호출하는 쪽에 마지막 방어선(2차)이 있어야 합니다.
추천 결과가 일부 부족하면 기본 진열로 **채우기만** 하고 2차 fallback으로 표시하지 않습니다. 이 경우는 디버그 패널의 "기본 진열로 채움 N개"로 확인합니다.
연관 상품도 같은 방식입니다. 추천 서버가 응답하지 못하면 같은 카테고리의 판매 중 상품으로 대체합니다.

## 6. 트래픽 시뮬레이터와 실습

A/B 화면에서 실행하거나 `POST /api/simulate {"users":200,"sessionsPerUser":3,"consumableShare":0.2,"seed":1,"newUserShare":0.1}`로 실행합니다. 상태는 `GET /api/simulate/status`로 봅니다.
- 가상 유저 id는 합성 데이터에 있는 유저(1~2000)에서 고릅니다. 샘플 유저 id는 지갑이 섞이지 않도록 제외합니다.
- `newUserShare` 비율만큼은 **학습 데이터에 없는 신규 유저**(id 980000부터)로 방문합니다. 처음에는 `NO_CANDIDATES`(cold start)지만, 이들의 클릭·구매가 다음 파이프라인에서 학습되어 개인화 후보가 생깁니다(루트 DEV_REPORT 3단계에서 확인).
- 시뮬레이터는 실제 클라이언트와 **같은 경로**(ShopService → recommend-api → EventTracker → 전달 큐)를 탑니다. 그래서 시뮬레이션 이벤트도 recommend-api로 전달되어 다음 학습 데이터가 됩니다.
- 유저별 선호 카테고리 2개는 `../data/raw/events`의 과거 클릭·구매로 추정합니다(검증 때 1,932명). 로그가 없으면 userId 해시로 정합니다.
- 클릭 확률은 `5% × 위치감쇠(1/(1+0.125·(pos-1))) × (선호 카테고리면 4배)`이고, 클릭 후 구매 확률은 선호 35%, 비선호 10%입니다.

**실습 1 — 실험군 CTR 비교**: 파이프라인과 recommend-api를 띄운 뒤 A/B 화면에서 "이벤트 기록 초기화"를 누르고 500명×3세션을 시뮬레이션합니다. control(popularity)과 treatment(item_cf)의 CTR·CVR, lift, z 값을 비교합니다. 유저 수를 50명으로 줄이면 z 값이 어떻게 흔들리는지도 봅니다. 표본 크기와 유의성 감각을 익히는 실습입니다.

**실습 2 — 장애 주입과 두 겹의 fallback**:
- (a) recommend-api를 끄고 상점을 새로고침합니다. 빨간 배너가 뜨고 `CONNECTION_REFUSED`가 표시되는지 봅니다.
- (b) recommend-api의 `POST /admin/chaos?failureRate=1.0`을 걸어 DB 조회가 실패하게 합니다. 응답은 오지만 treatment 유저는 `DB_ERROR`/`CIRCUIT_OPEN`의 노란 배너(1차)를 봅니다.
- (c) `latencyMs=500`처럼 지연을 주고 캐시를 비우면(`/admin/cache/invalidate`) 게임 서버의 300ms 타임아웃에 걸려 `TIMEOUT`(2차)이 됩니다.
- 시뮬레이션을 돌리면 A/B 표에서 `(none)` 행이 늘어나는 것도 확인합니다.

**실습 3 — 피드백 루프 체험**:
1. 시뮬레이션을 돌립니다. A/B 화면 하단 "전달 성공"이 늘고, 루트 `data/raw/api-events/`에 JSONL이 쌓이는지 봅니다.
2. 파이프라인 `ingest transform train evaluate publish`를 실행합니다.
3. 상점 디버그 패널의 `modelVersion`이 새 버전으로 바뀌는지 확인합니다(recommend-api가 5초마다 폴링).
4. 같은 seed로 다시 시뮬레이션해 CTR이 어떻게 변하는지 봅니다.

**실습 4 — 1회성 상품과 cold start**: "신규 유저"로 들어가 디버그 패널에서 `NO_CANDIDATES`(1차 fallback)를 확인합니다. 1회성 상품을 산 뒤 상점으로 돌아가면 카드가 빠지고 "보유라서 제외"가 늘어나는지 봅니다. 추천 서버에 purchase 이벤트가 도착하기 전에도 게임 서버가 먼저 걸러 준다는 점을 관찰합니다.
더 해 볼 것: `TrafficSimulator.clickProbability`에서 위치 감쇠를 없애고 카드 source별 CTR이나 순위별 클릭 분포가 어떻게 달라지는지 봅니다.

## 7. 코드 구조

| 패키지 | 내용 |
|---|---|
| `recapi` | `RecommendApiClient`(JDK HttpClient + RestClient, 타임아웃, 실패 유형 분류), `RecDtos`(계약 사본), `RecCall`(결과 + Outcome) |
| `shop` | `ShopService`(BFF 핵심: 추천 → 화면 카드, 2차 fallback, 구매, 상세), `DefaultDisplay`(기본 진열), `ShopViews` |
| `event` | `EventTracker`(귀속·중복 제거), `EventForwarder`(비동기 배치 전송·재시도·유실 집계), `EventStore`(메모리 + JSONL) |
| `abtest` | `AbStats`(CTR·CVR·lift·two-proportion z, 순수 함수) |
| `sim` | `TrafficSimulator`, `PreferenceModel` |
| `user` / `catalog` | 게임 서버의 유저 상태(메모리)와 상품 마스터 |
| `web` | `ShopController`(`/api/*`), 오류 응답 |
| `resources/static` | `index.html`, `app.js`, `style.css` |

## 8. 검증 결과

검증일: 2026-11-30. JDK 21.0.13(`~/.local/jdk`), Gradle Wrapper 8.14.3(sample-shop 자체 wrapper). 루트 `./gradlew`는 실행하지 않았고, `sample-shop/` 밖의 파일은 수정하지 않았습니다.

### 빌드·테스트
`cd sample-shop && ./gradlew build` → **BUILD SUCCESSFUL, 테스트 49개 모두 통과**(실패 0). 1차 개발 때 38개였고, 루트 3·4단계에서 recommend-api와 연동하면서 늘었습니다.

| 테스트 | 개수 | 확인한 것 |
|---|---|---|
| `RecommendApiClientTest` (MockWebServer) | 7 | 정상 응답 파싱 + 모르는 필드 무시, `X-Request-Id` 전달, **타임아웃**, **5xx**, 4xx, 깨진 JSON, **연결 거부**, similar 경로, 이벤트 POST |
| `ShopServiceTest` (MockWebServer) | 13 | 정상(추천 순서, position, 실험 메타), 추천 서버 내부 fallback, **타임아웃·5xx·연결 거부 → 기본 진열 + 실험군 null**, 빈 목록 → `EMPTY_RESPONSE`, 보유 1회성 제외, 구매, 연관 fallback, 모르는 slot, **2단계 필드(rerank·캠페인·설정 버전·campaign_pin)**, **SLOT_DISABLED → 빈 영역**, **기본 진열 카드 이벤트는 실험군 없이 기록** |
| `EventTrackerTest` | 5 | 귀속 정보 채우기, 중복 제거, purchase는 중복 제거 안 함, 남의 requestId 귀속 안 됨, 잘못된 eventType |
| `EventForwarderTest` (MockWebServer) | 9 | 요청 본문(position·source 포함), 단건 모드 재큐잉·보존·4xx 버림·큐 상한·연결 거부, **배치 모드 부분 거절 / 404 → 단건 전환 / 5xx → 통째로 재시도 대기** |
| `AbStatsTest` | 4 | CTR·CVR·lift·z, `(none)` 분리, 슬롯별 키, 필터, **기본 진열 이벤트는 실험군이 찍혀 있어도 `(none)`** |
| `TrafficSimulatorTest` | 5 | 클릭 확률, 선호 카테고리 결정성, 추천 서버 없이 시뮬레이션, **신규 유저 비율**, **과거 로그가 바뀌면 선호 모델 다시 읽기** |
| `CatalogTest` | 2 | 현재 상품 파일 읽기·변경 시 재로딩·빈 파일이면 이전 목록 유지, 파일 없으면 스냅샷 |
| `ShopApplicationTest` (@SpringBootTest + MockMvc, 추천 서버 꺼짐) | 4 | `/api/shop` 기본 진열 + 배너, 구매 → 진열에서 빠짐 → 재구매 409, 이벤트 배치 중복 제거와 A/B 집계, 미로그인 401, 정적 화면 |

실제 recommend-api·model-server·admin-console과의 연동(정상 응답, 캠페인 PIN, 시뮬레이터 → 웨어하우스 → 재학습)은 루트 `docs/DEV_REPORT.md` 3단계에서 확인했습니다.

### recommend-api 없이 직접 띄워 확인한 것 (1차 개발 당시)
`java -jar build/libs/sample-shop-0.1.0.jar`로 실행했고, 8080에는 아무것도 떠 있지 않았습니다. 브라우저는 Windows Chrome headless를 별도 임시 프로필로 띄워 DevTools 프로토콜로 조작하고 캡처했습니다.
- **상점 메인**: 빨간 배너 "⚠ 추천 서버 응답 없음 — 게임 서버 기본 진열을 보여줍니다 (CONNECTION_REFUSED)", 카드 10장(source `bff_default`)이 표시됐습니다. 디버그 패널에는 2차 fallback, requestId `shop-…`, 응답 시간 3ms가 나왔습니다. 연결 거부는 즉시 실패하므로 화면 지연이 없습니다.
- **소모품 상점**: 기본 진열 10장이 무기강화석·소모품으로만 구성됐습니다.
- **상품 상세**: 연관 상품 6장이 같은 카테고리로 대체됐고, 귀속 정보(requestId·slot·position=3)가 표시됐습니다.
- **구매**: 1회성 탈것을 사면 골드가 37,700 차감되고, 상점으로 돌아가면 그 카드가 빠지고 다음 상품이 채워졌습니다. curl로 1회성 코스튬 구매 → 재조회에서 빠짐도 확인했습니다.
- **이벤트**: 브라우저 IntersectionObserver 노출 22건과 클릭 1건이 서버에 기록됐습니다. A/B 표에서는 모두 `(none)` 그룹으로 집계됐습니다.
- **시뮬레이터**: 50명×2세션 = 100세션(노출 1,000, 클릭 72, 구매 21)이 0.4초 만에 끝났고, 100세션 모두 기본 진열이었습니다. 선호 카테고리는 과거 로그 기반(1,932명)으로 잡혔습니다.
- **이벤트 전달**: recommend-api가 없어서 전달 성공 0, 대기 1,068, 실패 시도 75, 버림 0이었고, `lastError=CONNECTION_REFUSED`가 표시됐습니다. 그동안에도 화면과 구매는 정상 동작했습니다.
- **재시작 후**: 로컬 이벤트 1,128건을 JSONL에서 다시 읽어 A/B 표가 유지됐습니다.
- **모바일 폭(390px)**: 가로 스크롤이 없습니다. 디버그 패널의 긴 오류 문자열이 넘치던 문제는 수정 후 다시 확인했습니다.

### 알려진 한계 (현재 기준)
- **recommend-api가 오래 꺼져 있을 때**: 배치 전송이 실패하면 그 배치를 통째로 다시 큐에 넣고 이번 flush를 멈춥니다. 같은 배치가 3번 실패하면 버립니다. 큐 상한(1만 건)을 넘으면 새 이벤트를 버립니다. 서버가 살아나면 남은 큐를 보내지만 원래 시간 순서는 보장하지 않습니다(`ts`는 원래 발생 시각). 재시작하면 큐는 사라집니다(디스크 큐 아님). 로컬 JSONL에는 남습니다.
- 상품 목록은 sample-shop(파일 30초 주기)과 recommend-api(서빙 DB `item` 테이블, 60초 주기 + 모델 전환 시)가 각자 갖고 있습니다. 파이프라인 직후 잠깐 어긋날 수 있고, 그동안 recommend-api가 모르는 상품의 이벤트는 거절되어 "버림"으로 집계됩니다.
- 유저 상태(골드·보유)는 메모리에만 있어 재시작하면 초기화됩니다. 샘플 유저는 합성 데이터에서 산 상품을 반영하지 않고 빈 인벤토리로 시작합니다.
- 로그인은 `X-User-Id` 헤더를 그대로 믿는 흉내이고 인증이 아닙니다. `/api/ab-stats/reset`, `/api/simulate`도 보호되어 있지 않습니다(학습용).
- 시뮬레이터 z 값은 노출 단위 독립을 가정한 근사치입니다. 엄밀하게는 유저 단위 분석이 필요합니다. 클릭 확률 모델(선호 카테고리 4배 + 위치 감쇠)이 A/B 결과를 대부분 결정합니다.
- 장시간 실행하면 메모리 이벤트 목록이 계속 늘어납니다(학습용 규모 가정).
- 화면(JS)은 자동 테스트가 없습니다. 시뮬레이션 중 "중지" 버튼 상태와 SLOT_DISABLED 배너는 코드로만 확인했습니다(루트 DEV_REPORT 4단계).

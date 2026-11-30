# 2·3단계 + sample-shop 리뷰 결과 (Gemini 리뷰 → 메인 세션 검증)

Gemini(Antigravity)가 최신 스냅샷을 리뷰했고, 메인 세션이 주요 항목을 코드에서 직접 확인했다.
리뷰 시점 빌드: 루트 70개, sample-shop 45개, model-server pytest 14개 모두 통과.

Gemini 총평 요약: Kotlin+JPA 함정(일반 class 엔티티, plugin.jpa/allOpen, open-in-view=false)을 잘 피했고 JPA/MyBatis 구분도 설득력 있다.
1단계 리뷰 반영은 대부분 잘 됐고 회귀 테스트도 붙었다. 아래 항목을 다듬으면 된다.

`docs/ARCHITECTURE.md`, `docs/architecture.html`의 publish 순서 오류(파일 승격 → 포인터 전환 → CURRENT)는 메인 세션이 이미 고쳤다. 이 두 파일은 수정하지 않는다.

## 높음 (확인됨)

### 1. model-server: modelVersion으로 파일 경로를 그대로 조립 (경로 순회)
- `model-server/app/main.py` `RerankRequest.modelVersion: str | None` 제약 없음 → `model_store.py` `_get_or_load()`에서 `self.models_dir / version / MODEL_FILE`.
  `../..`나 `/tmp/x` 같은 절대 경로가 오면 모델 디렉터리를 벗어난다.
- 수정: `Field(pattern=r"^v[0-9]{8}-[0-9]{6}$")` 수준의 허용 패턴, 그리고 `resolve()` 후 `is_relative_to(models_dir)` 확인. 테스트 추가.

### 2. model-server에 모델이 없어도 recommend-api가 재랭킹 성공으로 집계
- model-server는 모델이 없으면 200 + `modelVersion: null` + 배치 순서 그대로를 돌려준다.
  `ModelServerClient.Response`는 `versionMismatch`를 받지 않고 `modelVersion == null`도 확인하지 않아 `applied=true`, `outcome=success`가 된다.
- 영향: 재랭킹이 안 됐는데 응답·메트릭이 성공으로 보인다. 실험 해석과 장애 감지가 왜곡된다.
- 수정: `modelVersion == null`이면 `applied=false, reason=NO_MODEL`, outcome도 별도 값. `versionMismatch`도 응답의 rerank 정보와 메트릭에 반영. 테스트 추가.

### 3. 캠페인 BOOST가 음수 점수에서 역효과
- `CampaignRules.applyBoosts()`는 `score * factor`. `BprMfModel.recommend()`는 시그모이드 없는 원시 점수(`b_i + p·q`)라 음수·0이 나온다.
  슬롯 전략이 bpr_mf이고 재랭킹이 꺼졌거나 실패하면 부스트할수록 순위가 내려간다.
- 수정: 부스트를 순위 기반 또는 정규화된 점수(예: 후보 내 min-max 후 곱)에 적용하거나, 서빙 점수를 양수 구간으로 저장. 어느 쪽이든 이유를 주석으로. 음수 점수 테스트 추가.

## 중간 (확인됨)

4. **WarmUp 실행 순서 미보장** — `WarmUp`의 인자 없는 `@Order`는 LOWEST_PRECEDENCE로, `ActiveModelHolder`·`ServingConfigHolder`·`CatalogService`의 ApplicationReadyEvent 리스너(기본값도 LOWEST)와 같다.
   지금은 우연히 맞는 순서로 돈다. 로드 리스너에 명시적 순서를 주거나, WarmUp 진입 시 필요한 refresh를 직접 보장. 워밍업 중 model-server 실패가 서킷을 열어 두지 않게 하는 것도 고려.
5. **admin-console 동시성**
   - `ModelVersionService.rollback()`이 잠금 없는 `mapper.pointer()`로 previous를 읽고, `activate()`도 target·popularRows를 `pointerForUpdate()` 전에 확인한다. pipeline 쪽은 3단계에서 고쳤지만 admin-console 쪽은 그대로다(1단계 #7의 미완). 잠금을 먼저 잡고 확인.
   - `ExperimentService.start()`: RUNNING 조회 후 변경이라 두 실험이 동시에 RUNNING이 될 수 있다. 잠금 행이나 DB 제약으로.
   - `SlotEntity`: 할당 ID + 원시 타입 `@Version`이라 `save()`가 persist 대신 merge할 수 있다(Gemini 추정, 동작 확인 필요). 확인 후 `Persistable` 또는 `persist()`.
6. **sample-shop: SLOT_DISABLED 무시 + 2차 fallback 이벤트가 실험군에 섞임**
   - `ShopService.shop()`은 빈 목록이면 이유와 상관없이 `EMPTY_RESPONSE`로 기본 진열을 채운다. `SLOT_DISABLED`는 "영역을 숨겨라"라는 운영 의도이므로 빈 영역으로 둔다.
   - `remember()`가 `bffFallback=true`일 때도 응답의 experimentGroup을 그대로 기록하고, `AbStats.group()`은 experimentGroup만 본다. 그래서 기본 진열 노출·클릭이 control/treatment CTR에 섞인다(주석·README 설명과 반대). bffFallback이면 그룹을 `(none)`으로.
7. **model-server `async def`에서 블로킹 작업** — `/v1/rerank`가 async인데 `store.get()`(파일 읽기 + JSON 파싱 + Lock)과 순수 Python `rerank()`를 이벤트 루프에서 직접 실행. 새 버전 첫 로드 때 다른 요청이 전부 멈춰 100ms 타임아웃에 걸릴 수 있다. `def` 핸들러(스레드풀)로 바꾸거나 `asyncio.to_thread`.
8. **슬롯 검증과 사용이 서로 다른 설정 스냅샷** — `RecommendationController`가 `config.current()`로 슬롯 존재를 확인하고, `RecommendationService`가 다시 `config.current()`를 읽는다. 그 사이 설정이 바뀌면 `slot`이 null → NPE(500). 서비스 안에서 한 스냅샷으로 검증·사용.
9. **문서 불일치**
   - `sample-shop/README.md`: 테스트 38개(실제 45), "배치 API가 없어 단건 POST로 보낸다"(실제 `/v1/events/batch`, 200건), 해결된 옛 한계가 남아 있음.
   - `docs/LEARNING.md`: Airflow 표의 "as-of 파라미터 필요(과제)"는 이미 구현됨. test 구간 표기 `[as-of−14일, as-of)`와 SQL(`<= as-of`)의 경계가 다름(코드와 문서 중 하나로 통일).
   - `docs/EXERCISES.md`: 과제 #4(user_profile 적재), #11(campaign_pin을 이벤트에)이 이미 구현됨 → 다른 과제로 바꾸거나 "구현을 읽고 확장"하는 과제로.
   - `docs/DEV_REPORT.md` 3단계: 워밍업 횟수(실제 8유저 × 4슬롯 × 20 = 640회 + 연관 160회인지 확인), 추천 서버 카탈로그 출처(CSV가 아니라 서빙 DB item 테이블).
   - `docker-compose.yml`, `README.md`: Airflow standalone이 admin/admin 환경 변수를 무시하고 무작위 비밀번호를 만든다는 지적(Gemini 주장, 미검증 — Docker 없음). 공식 문서 기준으로 확인 후 안내 수정.

## 낮음

10. **1단계 수정의 잔여 빈틈**: `RankingMetrics.coverage()`에 k ≤ 0 방어 없음 / `PipelineIntegrationTest`가 JSONL 파일 대신 `raw.events`에 직접 INSERT해서 `ingest_api_events.sql` 파싱이 검증되지 않음 / `PublishStage`의 `promoteStaging`·`activate` 예외가 FAILED 처리 밖 / PIN이 보충된 인기 상품을 밀어내도 `INSUFFICIENT_CANDIDATES`로 표시(최종 목록 기준으로 판정).
11. **sample-shop UI**: 시뮬레이션 중 "중지" 버튼이 활성화되지 않음(`app.js`의 `simStop.disabled`) / `TrafficSimulator`의 선호 모델이 최초 1회만 로드됨.
12. **admin-console**: 실험 목록 N+1(`groups` 지연 로딩) / `admin-seed.sql`의 treatment 시드가 조건에 따라 중복 삽입돼 비율 합이 100을 넘을 수 있음 / `ExperimentService.update()`가 name을 조용히 무시.
13. **기타**: `rerank.py` `_sigmoid` 큰 음수 입력 시 OverflowError / Grafana 패널 7이 클라이언트 평균과 서버 p95를 비교 / 배치 이벤트 API가 건마다 파일 open/close와 Redis 2 RTT(파일 1회 append, Redis 파이프라인으로).

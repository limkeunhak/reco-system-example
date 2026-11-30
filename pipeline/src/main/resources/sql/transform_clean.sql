-- ═══════════════════════════════════════════════════════════════
-- 3단계 transform (1/2): 정제 + 시간 기준 train/test 분할
--
-- 이 파일의 SQL 은 Snowflake 에서도 거의 그대로 돈다 (QUALIFY, DATEDIFF, INTERVAL 모두 지원).
-- Snowflake 에서는 이런 SQL 을 Task(스케줄 SQL) 나 dbt 모델로 만들어 주기 실행하고,
-- 큰 테이블은 CLUSTER BY (ts) 로 기간 필터 성능을 확보한다.
-- ═══════════════════════════════════════════════════════════════
CREATE SCHEMA IF NOT EXISTS stg;
CREATE SCHEMA IF NOT EXISTS feat;

-- 정제된 이벤트
--  1) event_id 기준 중복 제거 (네트워크 재전송 등으로 같은 로그가 두 번 올 수 있다)
--  2) 이벤트 타입 정규화 (CLICK → click), 알 수 없는 타입 제거
--  3) 마스터에 없는 상품 제거 (참조 무결성. 없는 상품은 추천할 수도 없다)
--  4) 배치 기준 시각(as-of) 이후의 이벤트 제외 (아래 split_info 설명)
--
-- 유저 마스터에 없는 유저는 "버리지 않는다" (LEFT JOIN, 1단계 리뷰 #4).
--  유저 마스터(raw.users)는 하루 한 번 스냅샷인데, 그 사이 가입해 행동한 신규 유저의 이벤트를 버리면
--  cold-start 유저가 아무리 행동해도 다음 배치에서 개인화되지 않는다. 학습에 필요한 것은 행동이지 유저 속성이 아니다.
--  is_new_user 로 표시해 두고 TransformStage 가 건수를 로그로 남긴다.
CREATE OR REPLACE TABLE stg.events AS
SELECT e.event_id, e.ts, e.user_id, e.item_id, LOWER(e.event_type) AS event_type, e.slot, e.source,
       e.request_id, e.model_version, e.experiment_group, e.position, e.rec_source,
       (u.user_id IS NULL) AS is_new_user
FROM raw.events e
LEFT JOIN raw.users u ON u.user_id = e.user_id
JOIN raw.items i ON i.item_id = e.item_id
WHERE e.event_id IS NOT NULL
  AND e.ts IS NOT NULL
  AND e.ts < TIMESTAMP '${asOf}'   -- 반열린 구간 [.., as-of): as-of 시각 정각 이벤트는 다음 배치 몫 (4단계 리뷰 #9, 문서 표기와 통일)
  AND LOWER(e.event_type) IN ('impression', 'click', 'purchase')
QUALIFY ROW_NUMBER() OVER (PARTITION BY e.event_id ORDER BY e.ts) = 1;

CREATE OR REPLACE TABLE stg.items AS
SELECT item_id, name, category, price, on_sale, one_time, released_at FROM raw.items;

-- 시간 기준 분할 기준점.
-- 왜 랜덤 분할이 아니라 시간 분할인가? 실제 서비스는 "과거로 학습해서 미래를 맞히는" 문제다.
-- 랜덤 분할하면 미래 정보가 학습에 섞여(누수) 오프라인 점수가 실제보다 좋게 나온다.
--
-- 기준은 "배치 기준 시각(as-of)" 이다 (1단계 리뷰 #3). 예전엔 MAX(ts) 였는데, 시계가 틀린 기기의 미래 이벤트 한 건이
-- cutoff 를 밀어 test 집합이 비거나, 합성 데이터와 오늘 들어온 API 이벤트가 섞여 분할이 흔들렸다.
-- as-of 는 기본 = 배치 실행 시각, 재현하려면 --pipeline.transform.as-of=2026-11-30T00:00:00 처럼 고정한다.
-- Airflow 에서는 {{ data_interval_end }} 를 넘기면 백필 때도 그날 기준으로 다시 만들 수 있다.
CREATE OR REPLACE TABLE feat.split_info AS
SELECT TIMESTAMP '${asOf}' AS as_of_ts,
       TIMESTAMP '${asOf}' - INTERVAL '${testDays} days' AS cutoff_ts,
       (SELECT MAX(ts) FROM stg.events) AS max_ts;

CREATE OR REPLACE TABLE feat.train_events AS
SELECT e.* FROM stg.events e CROSS JOIN feat.split_info s WHERE e.ts < s.cutoff_ts;

CREATE OR REPLACE TABLE feat.test_events AS
SELECT e.* FROM stg.events e CROSS JOIN feat.split_info s WHERE e.ts >= s.cutoff_ts;

-- 평가 정답: test 기간에 클릭 또는 구매한 (유저, 상품). 노출만 된 것은 정답이 아니다.
CREATE OR REPLACE TABLE feat.test_ground_truth AS
SELECT user_id, item_id,
       MAX(CASE WHEN event_type = 'purchase' THEN 1 ELSE 0 END) AS purchased
FROM feat.test_events
WHERE event_type IN ('click', 'purchase')
GROUP BY user_id, item_id;

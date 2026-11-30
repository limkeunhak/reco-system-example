-- ═══════════════════════════════════════════════════════════════
-- 2단계 ingest: 원천 파일 → 웨어하우스 raw 스키마
--
-- raw 스키마 원칙: "받은 그대로" 적재한다. 정제/변환은 다음 단계(transform)에서.
-- 그래야 정제 로직이 바뀌어도 raw 에서 다시 만들 수 있다 (ELT 방식).
--
-- Snowflake 라면 이렇게 한다:
--   CREATE STAGE raw_stage URL='s3://game-logs/' FILE_FORMAT=(TYPE=CSV SKIP_HEADER=1)
--   COPY INTO raw.events FROM @raw_stage/events/ PATTERN='.*[.]csv'
--   COPY INTO 는 이미 적재한 파일을 메타데이터로 기억해서 다시 실행해도 중복 적재하지 않는다(증분 적재).
--   운영에선 Snowpipe(파일 도착 시 자동 적재)나 Kafka connector 를 쓰기도 한다.
-- 여기서는 단순하게 매번 전체 재적재(CREATE OR REPLACE)해서 멱등성을 확보한다.
-- ═══════════════════════════════════════════════════════════════
CREATE SCHEMA IF NOT EXISTS raw;

CREATE OR REPLACE TABLE raw.users AS
SELECT *, CURRENT_TIMESTAMP AS _loaded_at
FROM read_csv('${rawDir}/users/*.csv', header = true,
     columns = {'user_id': 'BIGINT', 'level': 'INTEGER', 'signup_date': 'DATE', 'pay_tier': 'VARCHAR'});

CREATE OR REPLACE TABLE raw.items AS
SELECT *, CURRENT_TIMESTAMP AS _loaded_at
FROM read_csv('${rawDir}/items/*.csv', header = true,
     columns = {'item_id': 'BIGINT', 'name': 'VARCHAR', 'category': 'VARCHAR', 'price': 'INTEGER',
                'on_sale': 'BOOLEAN', 'one_time': 'BOOLEAN', 'released_at': 'DATE'});

-- 게임 서버 로그 (일자별 CSV 여러 개를 glob 으로 한 번에 읽는다 = Stage 의 PATTERN 과 같은 역할)
-- 추천 귀속 컬럼(request_id ~ rec_source)은 API 수집 이벤트에만 있다. 게임 로그 쪽은 NULL 로 맞춰 두고 한 테이블에 합친다.
--   source     = 로그 출처 (game_log | api)
--   rec_source = 추천 응답에서 이 카드를 고른 로직 (item_cf / popularity / campaign_pin ...)
CREATE OR REPLACE TABLE raw.events AS
SELECT event_id, ts, user_id, item_id, event_type, slot, session_id,
       CAST(NULL AS VARCHAR) AS request_id, CAST(NULL AS VARCHAR) AS model_version,
       CAST(NULL AS VARCHAR) AS experiment_group, CAST(NULL AS INTEGER) AS position, CAST(NULL AS VARCHAR) AS rec_source,
       'game_log' AS source, filename AS _file, CURRENT_TIMESTAMP AS _loaded_at
FROM read_csv('${rawDir}/events/*.csv', header = true, filename = true,
     columns = {'event_id': 'VARCHAR', 'ts': 'TIMESTAMP', 'user_id': 'BIGINT', 'item_id': 'BIGINT',
                'event_type': 'VARCHAR', 'slot': 'VARCHAR', 'session_id': 'VARCHAR'});

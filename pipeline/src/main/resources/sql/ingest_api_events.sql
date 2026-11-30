-- 추천 API 가 POST /v1/events 로 수집한 이벤트(JSON Lines) 도 같은 raw.events 에 합친다.
-- 이것이 "서빙 → 로그 → 다음 학습" 피드백 루프다.
--
-- 귀속(attribution) 필드를 버리지 않고 웨어하우스까지 가져온다:
--   request_id       어느 추천 응답에서 나온 노출/클릭인가 (노출-클릭 조인의 키)
--   model_version    어느 모델 버전이 보여줬나 (버전별 온라인 성과)
--   experiment_group A/B 실험군 (그룹별 CTR/CVR 비교)
--   position         화면 위치 (위치 편향 분석/보정)
--   source           카드를 고른 로직 → rec_source (캠페인 고정 노출 효과와 알고리즘 효과 분리)
-- JSON 에 키가 없는 예전 이벤트는 NULL 이 된다 (columns 로 스키마를 고정해 두었기 때문에 읽기가 깨지지 않는다).
--
-- Snowflake 라면 VARIANT 컬럼으로 JSON 을 그대로 받아 놓고 (COPY INTO ... FILE_FORMAT=(TYPE=JSON))
-- raw:event_id::STRING 처럼 꺼내 쓰는 방식을 많이 쓴다.
INSERT INTO raw.events
SELECT event_id, CAST(ts AS TIMESTAMP), user_id, item_id, event_type, slot, CAST(NULL AS VARCHAR) AS session_id,
       request_id, model_version, experiment_group, position, source AS rec_source,
       'api' AS source, filename AS _file, CURRENT_TIMESTAMP AS _loaded_at
FROM read_json('${apiEventsDir}/*.jsonl', format = 'newline_delimited', filename = true,
     columns = {'event_id': 'VARCHAR', 'ts': 'VARCHAR', 'user_id': 'BIGINT', 'item_id': 'BIGINT',
                'event_type': 'VARCHAR', 'slot': 'VARCHAR', 'request_id': 'VARCHAR', 'model_version': 'VARCHAR',
                'experiment_group': 'VARCHAR', 'position': 'INTEGER', 'source': 'VARCHAR'});

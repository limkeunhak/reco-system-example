-- ═══════════════════════════════════════════════════════════════
-- 3단계 transform (2/2): 피처/학습 테이블. 같은 SQL 을 두 번 실행한다.
--   suffix=''      events=feat.train_events  기준시각=cutoff_ts → 평가용 모델 학습 (test 기간 정보 차단)
--   suffix='_full' events=stg.events          기준시각=as_of_ts  → 실제 서빙용 모델 학습 (최신 데이터까지)
-- 평가용 피처를 만들 때 test 기간 이벤트를 쓰면 "데이터 누수" 가 된다. 기준시각도 반드시 분할점이어야 한다.
-- ═══════════════════════════════════════════════════════════════

-- 유저-상품 상호작용 점수 (implicit feedback)
-- 별점 같은 명시적 피드백이 없으므로 행동으로 선호를 추정한다: 클릭 1점, 구매 5점, 오래된 행동은 감쇠.
-- 노출만 되고 반응 없는 건 "싫어함" 이 아니라 "모름" 일 수 있어 점수에서 뺀다 (HAVING).
CREATE OR REPLACE TABLE feat.user_item_interaction${suffix} AS
SELECT e.user_id, e.item_id,
       SUM(CASE WHEN e.event_type = 'impression' THEN 1 ELSE 0 END) AS impressions,
       SUM(CASE WHEN e.event_type = 'click' THEN 1 ELSE 0 END)      AS clicks,
       SUM(CASE WHEN e.event_type = 'purchase' THEN 1 ELSE 0 END)   AS purchases,
       MAX(e.ts) AS last_ts,
       SUM(CASE e.event_type WHEN 'click' THEN ${clickWeight} WHEN 'purchase' THEN ${purchaseWeight} ELSE 0 END
           * EXP(-DATEDIFF('second', e.ts, s.ref_ts) / 86400.0 / ${decayDays})) AS score
FROM ${eventsTable} e
CROSS JOIN (SELECT ${refTsColumn} AS ref_ts FROM feat.split_info) s
GROUP BY e.user_id, e.item_id
HAVING SUM(CASE WHEN e.event_type IN ('click', 'purchase') THEN 1 ELSE 0 END) > 0;

-- 상품 인기도 (최근 N일).
-- ctr_smoothed 는 지금 모델 학습에 쓰지 않는다. 운영 콘솔/분석용 참고 지표이고, "CTR 기반 인기도" 로 바꿔 보는 실습 재료다.
-- 스무딩(+1 / +20): 노출 3번에 클릭 1번인 상품이 CTR 0.33 으로 1등이 되는 것을 막는다 (작은 표본 보정).
CREATE OR REPLACE TABLE feat.item_popularity${suffix} AS
SELECT i.item_id, i.category, i.on_sale,
       COUNT(CASE WHEN e.event_type = 'impression' THEN 1 END) AS impressions,
       COUNT(CASE WHEN e.event_type = 'click' THEN 1 END)      AS clicks,
       COUNT(CASE WHEN e.event_type = 'purchase' THEN 1 END)   AS purchases,
       (COUNT(CASE WHEN e.event_type = 'click' THEN 1 END) + 1.0)
         / (COUNT(CASE WHEN e.event_type = 'impression' THEN 1 END) + 20.0) AS ctr_smoothed,
       COALESCE(SUM(CASE e.event_type WHEN 'click' THEN ${clickWeight} WHEN 'purchase' THEN ${purchaseWeight} ELSE 0 END
           * EXP(-DATEDIFF('second', e.ts, s.ref_ts) / 86400.0 / ${popularityDecayDays})), 0) AS popularity_score
FROM stg.items i
CROSS JOIN (SELECT ${refTsColumn} AS ref_ts FROM feat.split_info) s
LEFT JOIN ${eventsTable} e
       ON e.item_id = i.item_id
      AND e.ts >= s.ref_ts - INTERVAL '${popularityWindowDays} days'
GROUP BY i.item_id, i.category, i.on_sale;

-- 이미 보유한 1회성 상품 (코스튬/펫 등). 추천 후보에서 제외해야 한다.
CREATE OR REPLACE TABLE feat.user_owned_item${suffix} AS
SELECT e.user_id, e.item_id, MIN(e.ts) AS acquired_at
FROM ${eventsTable} e
JOIN stg.items i ON i.item_id = e.item_id
WHERE e.event_type = 'purchase' AND i.one_time
GROUP BY e.user_id, e.item_id;

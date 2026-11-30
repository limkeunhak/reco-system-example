-- 통합 테스트용 최소 데이터 (모델 버전 v1)
INSERT INTO item (item_id, name, category, price, on_sale, one_time, updated_at) VALUES
 (1, '테스트 코스튬 1', 'COSTUME', 30000, TRUE, TRUE, CURRENT_TIMESTAMP),
 (2, '테스트 코스튬 2', 'COSTUME', 30000, TRUE, TRUE, CURRENT_TIMESTAMP),
 (3, '테스트 코스튬 3', 'COSTUME', 30000, TRUE, TRUE, CURRENT_TIMESTAMP),
 (4, '테스트 코스튬 4', 'COSTUME', 30000, TRUE, TRUE, CURRENT_TIMESTAMP),
 (5, '테스트 펫 1', 'PET', 20000, TRUE, TRUE, CURRENT_TIMESTAMP),
 (6, '테스트 펫 2', 'PET', 20000, TRUE, TRUE, CURRENT_TIMESTAMP),
 (7, '테스트 물약 1', 'CONSUMABLE', 1000, TRUE, FALSE, CURRENT_TIMESTAMP),
 (8, '테스트 물약 2', 'CONSUMABLE', 1000, TRUE, FALSE, CURRENT_TIMESTAMP),
 (9, '테스트 물약 3', 'CONSUMABLE', 1000, TRUE, FALSE, CURRENT_TIMESTAMP),
 (10, '테스트 물약 4', 'CONSUMABLE', 1000, TRUE, FALSE, CURRENT_TIMESTAMP),
 (11, '판매종료 코스튬', 'COSTUME', 30000, FALSE, TRUE, CURRENT_TIMESTAMP),
 (12, '테스트 강화석', 'WEAPON_ENHANCE', 3000, TRUE, FALSE, CURRENT_TIMESTAMP);

INSERT INTO model_version (version, status, created_at, activated_at) VALUES ('v1', 'ACTIVE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
INSERT INTO active_model_version (id, version, previous_version, switched_at) VALUES (1, 'v1', NULL, CURRENT_TIMESTAMP);

INSERT INTO rec_popular_item (model_version, rank_no, item_id, score) VALUES
 ('v1', 1, 10, 9.0), ('v1', 2, 9, 8.0), ('v1', 3, 8, 7.0), ('v1', 4, 7, 6.0),
 ('v1', 5, 12, 5.0), ('v1', 6, 6, 4.0), ('v1', 7, 5, 3.0), ('v1', 8, 4, 2.0);

-- (SYSTEM_RANGE 의 컬럼명은 대문자 X. DATABASE_TO_LOWER 라서 따옴표로 감싼다)
-- 유저 1~50 에게 item_cf 후보: 1, 2, 11(판매종료 → 필터되어야 함), 3, 5
INSERT INTO rec_user_candidate (model_version, algorithm, user_id, rank_no, item_id, score)
SELECT 'v1', 'item_cf', "X", 1, 1, 0.9 FROM SYSTEM_RANGE(1, 50);
INSERT INTO rec_user_candidate (model_version, algorithm, user_id, rank_no, item_id, score)
SELECT 'v1', 'item_cf', "X", 2, 2, 0.8 FROM SYSTEM_RANGE(1, 50);
INSERT INTO rec_user_candidate (model_version, algorithm, user_id, rank_no, item_id, score)
SELECT 'v1', 'item_cf', "X", 3, 11, 0.7 FROM SYSTEM_RANGE(1, 50);
INSERT INTO rec_user_candidate (model_version, algorithm, user_id, rank_no, item_id, score)
SELECT 'v1', 'item_cf', "X", 4, 3, 0.6 FROM SYSTEM_RANGE(1, 50);
INSERT INTO rec_user_candidate (model_version, algorithm, user_id, rank_no, item_id, score)
SELECT 'v1', 'item_cf', "X", 5, 5, 0.5 FROM SYSTEM_RANGE(1, 50);

INSERT INTO rec_item_similarity (model_version, item_id, rank_no, similar_item_id, score) VALUES
 ('v1', 1, 1, 2, 0.9), ('v1', 1, 2, 11, 0.8), ('v1', 1, 3, 3, 0.7);

-- 유저 속성 (캠페인 대상 조건 테스트): 짝수 = WHALE(레벨 80), 홀수 = NONE(레벨 10)
INSERT INTO user_profile (user_id, level, pay_tier, signup_date, updated_at)
SELECT "X", CASE WHEN MOD("X", 2) = 0 THEN 80 ELSE 10 END, CASE WHEN MOD("X", 2) = 0 THEN 'WHALE' ELSE 'NONE' END, NULL, CURRENT_TIMESTAMP
FROM SYSTEM_RANGE(1, 50);

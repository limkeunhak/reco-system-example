-- 초기 슬롯/실험. 이미 있으면 건드리지 않는다 (운영자가 바꾼 값 보존).
INSERT INTO rec_slot (slot_id, display_name, default_size, max_per_category, allowed_categories, strategy, rerank_enabled, frequency_cap, enabled, version, updated_at, updated_by)
VALUES ('shop_main', '상점 메인', 10, 3, '', 'EXPERIMENT', TRUE, 0, TRUE, 0, CURRENT_TIMESTAMP, 'seed')
ON DUPLICATE KEY UPDATE slot_id = slot_id;
INSERT INTO rec_slot (slot_id, display_name, default_size, max_per_category, allowed_categories, strategy, rerank_enabled, frequency_cap, enabled, version, updated_at, updated_by)
VALUES ('after_purchase', '결제 직후', 6, 2, '', 'item_cf', TRUE, 3, TRUE, 0, CURRENT_TIMESTAMP, 'seed')
ON DUPLICATE KEY UPDATE slot_id = slot_id;
INSERT INTO rec_slot (slot_id, display_name, default_size, max_per_category, allowed_categories, strategy, rerank_enabled, frequency_cap, enabled, version, updated_at, updated_by)
VALUES ('event_tab', '이벤트 탭', 8, 4, 'PACKAGE,COSTUME', 'popularity', FALSE, 0, TRUE, 0, CURRENT_TIMESTAMP, 'seed')
ON DUPLICATE KEY UPDATE slot_id = slot_id;
INSERT INTO rec_slot (slot_id, display_name, default_size, max_per_category, allowed_categories, strategy, rerank_enabled, frequency_cap, enabled, version, updated_at, updated_by)
VALUES ('consumable_shop', '소모품 상점', 10, 10, 'CONSUMABLE,WEAPON_ENHANCE', 'EXPERIMENT', FALSE, 0, TRUE, 0, CURRENT_TIMESTAMP, 'seed')
ON DUPLICATE KEY UPDATE slot_id = slot_id;

INSERT INTO experiment (name, salt, status, description, started_at, version, created_at, updated_at, updated_by)
VALUES ('rec-algo-v1', 'rec-algo-v1', 'RUNNING', '인기도(control) vs Item-CF(treatment)', CURRENT_TIMESTAMP, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'seed')
ON DUPLICATE KEY UPDATE name = name;
-- 두 그룹을 "그룹이 하나도 없을 때만" 한 문장으로 넣는다 (4단계 리뷰 #12).
-- 예전엔 treatment 를 "treatment 가 없으면" 따로 넣어서, 운영자가 그룹을 a/b 로 바꾼 뒤 재기동하면 treatment 50% 가 또 붙어 합이 150% 가 됐다.
INSERT INTO experiment_group (experiment_id, group_name, algorithm, traffic_percent, sort_order)
SELECT e.experiment_id, g.group_name, g.algorithm, g.traffic_percent, g.sort_order
FROM experiment e
CROSS JOIN (SELECT 'control' AS group_name, 'popularity' AS algorithm, 50 AS traffic_percent, 0 AS sort_order
            UNION ALL SELECT 'treatment', 'item_cf', 50, 1) g
WHERE e.name = 'rec-algo-v1' AND NOT EXISTS (SELECT 1 FROM experiment_group x WHERE x.experiment_id = e.experiment_id);

INSERT INTO admin_lock (lock_name) VALUES ('experiment_running') ON DUPLICATE KEY UPDATE lock_name = lock_name;

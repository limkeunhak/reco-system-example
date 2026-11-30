INSERT INTO item (item_id, name, category, price, on_sale, one_time, updated_at) VALUES
 (1, '테스트 코스튬', 'COSTUME', 30000, TRUE, TRUE, CURRENT_TIMESTAMP),
 (2, '테스트 펫', 'PET', 20000, TRUE, TRUE, CURRENT_TIMESTAMP),
 (3, '테스트 물약', 'CONSUMABLE', 1000, TRUE, FALSE, CURRENT_TIMESTAMP);
INSERT INTO model_version (version, status, created_at, activated_at) VALUES
 ('v1', 'RETIRED', TIMESTAMP '2026-11-01 00:00:00', TIMESTAMP '2026-11-01 00:00:00'),
 ('v2', 'ACTIVE', TIMESTAMP '2026-11-02 00:00:00', TIMESTAMP '2026-11-02 00:00:00'),
 ('v0', 'PURGED', TIMESTAMP '2026-10-01 00:00:00', NULL);
INSERT INTO active_model_version (id, version, previous_version, switched_at) VALUES (1, 'v2', 'v1', CURRENT_TIMESTAMP);
INSERT INTO rec_popular_item (model_version, rank_no, item_id, score) VALUES ('v1', 1, 1, 1.0), ('v2', 1, 2, 1.0);

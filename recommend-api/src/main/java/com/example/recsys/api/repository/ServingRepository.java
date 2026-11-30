package com.example.recsys.api.repository;

import com.example.recsys.api.domain.Item;
import com.example.recsys.api.domain.ScoredItem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 서빙 DB 조회. 모든 추천 조회는 model_version 조건을 포함한다 → 버전 전환 중에도 한 요청은 한 버전만 본다.
 * 쿼리 타임아웃은 spring.jdbc.template.query-timeout(1s) 로 전역 적용된다.
 */
@Repository
public class ServingRepository {

    public record ActivePointer(String version, String previousVersion, LocalDateTime switchedAt) {}

    private final JdbcTemplate jdbc;
    private final ChaosMonkey chaos;

    public ServingRepository(JdbcTemplate jdbc, ChaosMonkey chaos) {
        this.jdbc = jdbc;
        this.chaos = chaos;
    }

    public Optional<ActivePointer> findActivePointer() {
        return jdbc.query("SELECT version, previous_version, switched_at FROM active_model_version WHERE id = 1",
                (rs, i) -> new ActivePointer(rs.getString(1), rs.getString(2), rs.getObject(3, LocalDateTime.class))).stream().findFirst();
    }

    public List<ScoredItem> findPopular(String version) {
        return jdbc.query("SELECT item_id, score FROM rec_popular_item WHERE model_version = ? ORDER BY rank_no",
                (rs, i) -> new ScoredItem(rs.getLong(1), rs.getDouble(2)), version);
    }

    public List<ScoredItem> findCandidates(String version, String algorithm, long userId) {
        chaos.maybeInject();
        return jdbc.query("SELECT item_id, score FROM rec_user_candidate WHERE model_version = ? AND algorithm = ? AND user_id = ? ORDER BY rank_no",
                (rs, i) -> new ScoredItem(rs.getLong(1), rs.getDouble(2)), version, algorithm, userId);
    }

    public List<ScoredItem> findSimilar(String version, long itemId) {
        chaos.maybeInject();
        return jdbc.query("SELECT similar_item_id, score FROM rec_item_similarity WHERE model_version = ? AND item_id = ? ORDER BY rank_no",
                (rs, i) -> new ScoredItem(rs.getLong(1), rs.getDouble(2)), version, itemId);
    }

    public Set<Long> findOwnedItems(long userId) {
        chaos.maybeInject();
        return new HashSet<>(jdbc.queryForList("SELECT item_id FROM user_owned_item WHERE user_id = ?", Long.class, userId));
    }

    /** 구매 이벤트 수신 즉시 보유 처리 (다음 배치를 기다리지 않고 바로 필터에 반영). 중복이면 무시. */
    public void insertOwned(long userId, long itemId, LocalDateTime at) {
        jdbc.update("INSERT INTO user_owned_item (user_id, item_id, acquired_at) VALUES (?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE acquired_at = acquired_at", userId, itemId, at);
    }

    public Optional<com.example.recsys.api.domain.UserProfile> findUserProfile(long userId) {
        chaos.maybeInject();
        return jdbc.query("SELECT user_id, level, pay_tier FROM user_profile WHERE user_id = ?",
                (rs, i) -> new com.example.recsys.api.domain.UserProfile(rs.getLong(1), rs.getInt(2), rs.getString(3)), userId).stream().findFirst();
    }

    public List<Item> findAllItems() {
        return jdbc.query("SELECT item_id, name, category, price, on_sale, one_time FROM item",
                (rs, i) -> new Item(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getBoolean(5), rs.getBoolean(6)));
    }

    public List<Map<String, Object>> findModelVersions(int limit) {
        return jdbc.query("SELECT version, status, created_at, activated_at, note FROM model_version ORDER BY created_at DESC, version DESC LIMIT ?",
                (rs, i) -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("version", rs.getString(1));
                    m.put("status", rs.getString(2));
                    m.put("createdAt", rs.getObject(3, LocalDateTime.class)); // DB 의 로컬 시각 그대로 (pointer.switchedAt 과 같은 기준)
                    m.put("activatedAt", rs.getObject(4, LocalDateTime.class));
                    m.put("note", rs.getString(5));
                    return m;
                }, limit);
    }
}

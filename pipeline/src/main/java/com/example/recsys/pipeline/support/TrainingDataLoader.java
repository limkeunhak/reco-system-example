package com.example.recsys.pipeline.support;

import com.example.recsys.pipeline.model.ItemMeta;
import com.example.recsys.pipeline.model.TrainingData;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 웨어하우스 피처 테이블 → 메모리(TrainingData). suffix "" = 평가용(train 기간), "_full" = 서빙용(전체 기간).
 *
 * <p>모든 쿼리에 ORDER BY 를 붙이는 이유: DuckDB/Snowflake 는 병렬로 읽어서 ORDER BY 가 없으면 행 순서가 실행마다 다르다.
 * SGD(BPR) 는 데이터 순서에 따라 결과가 미세하게 달라지므로, 같은 seed 로 같은 결과(재현성)를 얻으려면 순서를 고정해야 한다.
 */
@Component
public class TrainingDataLoader {

    private final Warehouse warehouse;

    public TrainingDataLoader(Warehouse warehouse) {
        this.warehouse = warehouse;
    }

    public TrainingData load(String suffix) {
        var jdbc = warehouse.jdbc();
        Map<Long, ItemMeta> items = new HashMap<>();
        // 평가용(suffix "")은 분할 시점(cutoff)에 이미 출시된 상품만 쓴다 (1단계 리뷰 #6).
        // stg.items 는 "지금" 의 마스터라서, test 기간에 출시된 신상품까지 후보로 쓰면 학습 시점엔 알 수 없던 상품을 아는 셈이다
        // (마스터 테이블의 시점 누수. 판매 상태처럼 바뀌는 속성은 SCD 이력 테이블이 있어야 정확히 되돌릴 수 있다).
        String itemFilter = suffix.isEmpty()
                ? " WHERE released_at <= CAST((SELECT cutoff_ts FROM feat.split_info) AS DATE)" : "";
        jdbc.query("SELECT item_id, category, on_sale, one_time FROM stg.items" + itemFilter + " ORDER BY item_id", rs -> {
            items.put(rs.getLong(1), new ItemMeta(rs.getLong(1), rs.getString(2), rs.getBoolean(3), rs.getBoolean(4)));
        });
        Map<Long, Map<Long, Double>> interactions = new HashMap<>();
        jdbc.query("SELECT user_id, item_id, score FROM feat.user_item_interaction" + suffix + " ORDER BY user_id, item_id", rs -> {
            interactions.computeIfAbsent(rs.getLong(1), k -> new HashMap<>()).put(rs.getLong(2), rs.getDouble(3));
        });
        Map<Long, Double> popularity = new HashMap<>();
        jdbc.query("SELECT item_id, popularity_score FROM feat.item_popularity" + suffix + " ORDER BY item_id", rs -> {
            popularity.put(rs.getLong(1), rs.getDouble(2));
        });
        Map<Long, Set<Long>> owned = new HashMap<>();
        jdbc.query("SELECT user_id, item_id FROM feat.user_owned_item" + suffix + " ORDER BY user_id, item_id", rs -> {
            owned.computeIfAbsent(rs.getLong(1), k -> new HashSet<>()).add(rs.getLong(2));
        });
        return new TrainingData(items, interactions, popularity, owned);
    }
}

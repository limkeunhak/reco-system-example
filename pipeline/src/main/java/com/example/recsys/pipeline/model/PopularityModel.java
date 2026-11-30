package com.example.recsys.pipeline.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 인기도 모델 (베이스라인).
 *
 * <p>모두에게 같은 "최근 잘 팔리는 상품" 을 보여준다. 단순하지만 생각보다 강력해서, 새 모델은
 * 반드시 이것과 비교해야 한다("이 복잡한 모델이 인기순보다 나은가?").
 * 또한 이력이 없는 신규 유저(cold-start) 나 장애 시 fallback 으로 쓰인다.
 */
public final class PopularityModel {
    private PopularityModel() {}

    public static List<Scored> train(TrainingData data, int n) {
        List<Scored> all = new ArrayList<>();
        for (Map.Entry<Long, Double> e : data.popularity().entrySet()) {
            ItemMeta m = data.items().get(e.getKey());
            if (m != null && m.onSale() && e.getValue() > 0) all.add(new Scored(e.getKey(), e.getValue()));
        }
        return TopK.of(all, n);
    }
}

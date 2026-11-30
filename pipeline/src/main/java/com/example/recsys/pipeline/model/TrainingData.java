package com.example.recsys.pipeline.model;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 모델 학습 입력 묶음.
 *
 * @param items        상품 마스터
 * @param interactions 유저 → (상품 → 상호작용 점수)
 * @param popularity   상품 → 인기도 점수
 * @param owned        유저 → 이미 보유한 1회성 상품
 */
public record TrainingData(Map<Long, ItemMeta> items,
                           Map<Long, Map<Long, Double>> interactions,
                           Map<Long, Double> popularity,
                           Map<Long, Set<Long>> owned) {

    /** 이 유저에게 추천해도 되는 상품인가? (판매 중 + 이미 보유한 1회성 상품이 아님) */
    public boolean recommendable(long userId, long itemId) {
        ItemMeta m = items.get(itemId);
        if (m == null || !m.onSale()) return false;
        return !(m.oneTime() && owned.getOrDefault(userId, Set.of()).contains(itemId));
    }

    public List<Long> itemIds() {
        return items.keySet().stream().sorted().toList();
    }
}

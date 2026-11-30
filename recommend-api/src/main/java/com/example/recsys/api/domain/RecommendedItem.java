package com.example.recsys.api.domain;

/** 최종 응답에 나가는 상품. source = 이 상품을 고른 로직 (item_cf / popularity / similar ...) */
public record RecommendedItem(long itemId, String name, String category, int price, double score, String source) {
    public static RecommendedItem of(Item item, double score, String source) {
        return new RecommendedItem(item.itemId(), item.name(), item.category(), item.price(), score, source);
    }
}

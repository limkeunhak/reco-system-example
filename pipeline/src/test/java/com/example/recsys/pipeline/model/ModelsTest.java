package com.example.recsys.pipeline.model;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ModelsTest {

    /**
     * 작은 장난감 데이터: 상품 1,2 는 항상 같이 소비되고, 3,4 도 같이 소비된다. 5 는 판매중지, 6 은 1회성.
     * 유저 1~4 는 {1,2}, 유저 5~8 은 {3,4}, 유저 9 는 1 만, 유저 10 은 6 을 보유.
     */
    private TrainingData toy() {
        Map<Long, ItemMeta> items = new HashMap<>();
        items.put(1L, new ItemMeta(1, "COSTUME", true, false));
        items.put(2L, new ItemMeta(2, "COSTUME", true, false));
        items.put(3L, new ItemMeta(3, "PET", true, false));
        items.put(4L, new ItemMeta(4, "PET", true, false));
        items.put(5L, new ItemMeta(5, "PET", false, false));
        items.put(6L, new ItemMeta(6, "MOUNT", true, true));
        Map<Long, Map<Long, Double>> inter = new HashMap<>();
        for (long u = 1; u <= 4; u++) inter.put(u, new HashMap<>(Map.of(1L, 1.0, 2L, 1.0, 6L, 0.5)));
        for (long u = 5; u <= 8; u++) inter.put(u, new HashMap<>(Map.of(3L, 1.0, 4L, 1.0, 5L, 1.0)));
        inter.put(9L, new HashMap<>(Map.of(1L, 5.0)));
        inter.put(10L, new HashMap<>(Map.of(1L, 1.0, 6L, 5.0)));
        Map<Long, Double> pop = Map.of(1L, 10.0, 2L, 8.0, 3L, 6.0, 4L, 4.0, 5L, 100.0, 6L, 2.0);
        return new TrainingData(items, inter, pop, Map.of(10L, Set.of(6L)));
    }

    @Test
    void popularityExcludesNotOnSaleAndSortsByScore() {
        List<Scored> top = PopularityModel.train(toy(), 3);
        assertThat(top).extracting(Scored::itemId).containsExactly(1L, 2L, 3L); // 5 는 점수 1등이지만 판매중지
    }

    @Test
    void itemCfFindsCoConsumedItems() {
        ItemCfModel cf = ItemCfModel.train(toy(), 0.0);
        assertThat(cf.similarItems(1, 1)).extracting(Scored::itemId).containsExactly(2L);
        assertThat(cf.similarItems(3, 1)).extracting(Scored::itemId).containsExactly(4L);
        assertThat(cf.similarity(1, 3)).isZero(); // 같이 소비된 적 없음
        assertThat(cf.similarity(1, 2)).isEqualTo(cf.similarity(2, 1)); // 대칭
    }

    @Test
    void itemCfShrinkageLowersSimilarityOfRarePairs() {
        double noShrink = ItemCfModel.train(toy(), 0.0).similarity(1, 2);
        double shrink = ItemCfModel.train(toy(), 10.0).similarity(1, 2);
        assertThat(shrink).isLessThan(noShrink);
    }

    @Test
    void itemCfRecommendsNeighborsAndAppliesFilters() {
        TrainingData d = toy();
        ItemCfModel cf = ItemCfModel.train(d, 0.0);
        // 유저 9 는 1 만 봤다 → 1 의 이웃인 2 가 1순위
        assertThat(cf.recommend(9, d, 3).get(0).itemId()).isEqualTo(2L);
        // 유저 10 은 6(1회성)을 보유 → 후보에 6 이 나오면 안 된다
        assertThat(cf.recommend(10, d, 10)).extracting(Scored::itemId).doesNotContain(6L);
        // 판매중지 5 는 누구에게도 안 나온다
        assertThat(cf.recommend(5, d, 10)).extracting(Scored::itemId).doesNotContain(5L);
        // 이력 없는 유저 → 빈 후보 (서빙에서 인기도로 채움)
        assertThat(cf.recommend(999, d, 10)).isEmpty();
    }

    @Test
    void bprLearnsGroupPreference() {
        TrainingData d = toy();
        BprMfModel mf = BprMfModel.train(d, 8, 300, 0.05, 0.01, 1);
        // 유저 9 는 {1,2} 그룹과 비슷 → 2 가 3,4 보다 위에 와야 한다
        List<Long> recs = mf.recommend(9, d, 4).stream().map(Scored::itemId).toList();
        assertThat(recs.indexOf(2L)).isLessThan(recs.indexOf(3L));
        assertThat(mf.recommend(999, d, 4)).isEmpty();
    }

    /** 리뷰 #5 회귀: 모든 상품과 상호작용한 유저가 있어도 BPR 학습이 끝난다 (예전엔 음성 샘플링 do-while 무한 루프) */
    @Test
    void bprTerminatesWhenUserInteractedWithEveryItem() {
        TrainingData d = toy();
        Map<Long, Double> all = new HashMap<>();
        d.items().keySet().forEach(i -> all.put(i, 1.0));
        d.interactions().put(77L, all);
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                () -> BprMfModel.train(d, 4, 20, 0.05, 0.01, 1));
        // 전원이 전체 상품과 상호작용한 극단적인 경우(양성 쌍 0개)도 끝나야 한다
        Map<Long, Map<Long, Double>> onlyFull = new HashMap<>(Map.of(1L, all));
        var full = new TrainingData(d.items(), onlyFull, d.popularity(), Map.of());
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                () -> BprMfModel.train(full, 4, 20, 0.05, 0.01, 1));
    }

    /** 리뷰 #9 회귀: 점수 0 이하 상호작용은 유사도와 추천에 쓰지 않는다 */
    @Test
    void itemCfIgnoresNonPositiveScores() {
        TrainingData d = toy();
        d.interactions().put(50L, new HashMap<>(Map.of(1L, -3.0, 3L, -3.0)));  // 1 과 3 을 "음수로" 같이 봤다
        ItemCfModel cf = ItemCfModel.train(d, 0.0);
        assertThat(cf.similarity(1, 3)).isZero();
        assertThat(cf.recommend(50, d, 5)).isEmpty();
    }

    @Test
    void topKIsDeterministicOnTies() {
        var out = TopK.of(List.of(new Scored(3, 1.0), new Scored(1, 1.0), new Scored(2, 2.0)), 2);
        assertThat(out).extracting(Scored::itemId).containsExactly(2L, 1L);
    }
}

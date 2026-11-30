package com.example.recsys.pipeline.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Item-based 협업 필터링 (Item-CF).
 *
 * <p>아이디어: "A 를 산 사람들이 B 도 샀다" → A 와 B 는 비슷하다.
 * 상품을 "유저별 상호작용 점수 벡터" 로 보고, 두 상품 벡터의 코사인 유사도를 계산한다.
 * <pre>
 *   sim(i, j) = (Σ_u r_ui · r_uj) / (‖r_i‖ · ‖r_j‖)  ×  co(i,j) / (co(i,j) + λ)
 * </pre>
 * 뒤의 항은 shrinkage: 겹치는 유저가 2~3명뿐인데 우연히 유사도 1.0 이 나오는 걸 깎는다.
 *
 * <p>유저 추천: 유저가 상호작용한 상품들의 이웃을 점수 가중합으로 모은다.
 * <pre>  score(u, j) = Σ_{i ∈ history(u)} sim(i, j) · r_ui </pre>
 *
 * <p>왜 User-CF 가 아니라 Item-CF 인가? 상품 수(수백~수만)가 유저 수(수백만)보다 훨씬 작고 안정적이라
 * 유사도 표를 미리 계산해 두기 좋다. 아마존이 이 방식으로 유명해졌다.
 * 여기선 상품이 300개라 300×300 밀집 행렬로 계산하지만, 실무 규모에서는 희소 행렬, 상위 K 이웃만 유지,
 * Spark/Snowflake 에서 SQL self-join, 또는 근사 최근접 이웃(ANN) 검색을 쓴다.
 */
public final class ItemCfModel {

    private final long[] itemIds;
    private final Map<Long, Integer> index = new HashMap<>();
    private final double[][] sim;

    private ItemCfModel(long[] itemIds, double[][] sim) {
        this.itemIds = itemIds;
        this.sim = sim;
        for (int k = 0; k < itemIds.length; k++) index.put(itemIds[k], k);
    }

    public static ItemCfModel train(TrainingData data, double shrinkage) {
        long[] ids = data.itemIds().stream().mapToLong(Long::longValue).toArray();
        Map<Long, Integer> idx = new HashMap<>();
        for (int k = 0; k < ids.length; k++) idx.put(ids[k], k);
        int n = ids.length;

        double[][] dot = new double[n][n];
        int[][] co = new int[n][n];
        double[] normSq = new double[n];

        // 유저 한 명의 이력 안에서 모든 상품 쌍을 더한다 (= 행렬곱 RᵀR 을 희소하게 계산)
        for (Map<Long, Double> hist : data.interactions().values()) {
            int m = 0;
            int[] ks = new int[hist.size()];
            double[] rs = new double[hist.size()];
            for (var e : hist.entrySet()) {
                Integer k = idx.get(e.getKey());
                // 점수 0 이하는 "선호" 신호가 아니다 (음수 점수가 들어오면 코사인 부호가 뒤집혀 엉뚱한 이웃이 생긴다)
                if (k == null || e.getValue() <= 0) continue;
                ks[m] = k;
                rs[m++] = e.getValue();
            }
            for (int a = 0; a < m; a++) {
                normSq[ks[a]] += rs[a] * rs[a];
                for (int b = a + 1; b < m; b++) {
                    double v = rs[a] * rs[b];
                    dot[ks[a]][ks[b]] += v;
                    dot[ks[b]][ks[a]] += v;
                    co[ks[a]][ks[b]]++;
                    co[ks[b]][ks[a]]++;
                }
            }
        }

        double[][] sim = new double[n][n];
        for (int a = 0; a < n; a++) {
            for (int b = 0; b < n; b++) {
                if (a == b || co[a][b] == 0) continue;
                double cos = dot[a][b] / (Math.sqrt(normSq[a]) * Math.sqrt(normSq[b]));
                sim[a][b] = cos * co[a][b] / (co[a][b] + shrinkage);
            }
        }
        return new ItemCfModel(ids, sim);
    }

    /** 상품별 연관 상품 Top-N (서빙 DB rec_item_similarity 로 간다). 판매 여부는 서빙 시점에 다시 거른다. */
    public List<Scored> similarItems(long itemId, int n) {
        Integer a = index.get(itemId);
        if (a == null) return List.of();
        List<Scored> out = new ArrayList<>();
        for (int b = 0; b < itemIds.length; b++) {
            if (sim[a][b] > 0) out.add(new Scored(itemIds[b], sim[a][b]));
        }
        return TopK.of(out, n);
    }

    public double similarity(long i, long j) {
        Integer a = index.get(i), b = index.get(j);
        return (a == null || b == null) ? 0 : sim[a][b];
    }

    /** 유저 추천 후보 Top-N. 이력이 없으면 빈 리스트 → 서빙에서 인기도로 채운다. */
    public List<Scored> recommend(long userId, TrainingData data, int n) {
        Map<Long, Double> hist = data.interactions().getOrDefault(userId, Map.of());
        if (hist.isEmpty()) return List.of();
        double[] score = new double[itemIds.length];
        for (var e : hist.entrySet()) {
            Integer a = index.get(e.getKey());
            if (a == null || e.getValue() <= 0) continue;
            for (int b = 0; b < itemIds.length; b++) score[b] += sim[a][b] * e.getValue();
        }
        List<Scored> out = new ArrayList<>();
        for (int b = 0; b < itemIds.length; b++) {
            if (score[b] > 0 && data.recommendable(userId, itemIds[b])) out.add(new Scored(itemIds[b], score[b]));
        }
        return TopK.of(out, n);
    }
}

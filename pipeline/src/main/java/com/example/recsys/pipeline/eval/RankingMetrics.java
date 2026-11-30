package com.example.recsys.pipeline.eval;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 오프라인 랭킹 지표. 모두 "유저 한 명" 단위로 계산하고, 평가 대상 유저 평균을 낸다.
 *
 * <ul>
 *   <li><b>Precision@K</b>: 추천한 K개 중 정답 비율. "추천 슬롯을 얼마나 알차게 썼나"</li>
 *   <li><b>Recall@K</b>: 정답 중 K개 안에 들어온 비율. "유저가 실제로 원한 걸 얼마나 건졌나"</li>
 *   <li><b>NDCG@K</b>: 정답이 "위쪽" 에 있을수록 높은 점수. 상점 UI 는 위/왼쪽부터 보므로 순서가 중요하다.</li>
 *   <li><b>HitRate@K</b>: 정답이 하나라도 있으면 1.</li>
 *   <li><b>Coverage</b>: 전체 추천 결과에 등장한 서로 다른 상품 수 / 판매중 상품 수. 인기 상품만 돌려막는지 확인.</li>
 * </ul>
 */
public final class RankingMetrics {
    private RankingMetrics() {}

    public static double precisionAtK(List<Long> recs, Set<Long> relevant, int k) {
        if (k <= 0) return 0;
        return (double) hits(recs, relevant, k) / k;
    }

    public static double recallAtK(List<Long> recs, Set<Long> relevant, int k) {
        if (relevant.isEmpty() || k <= 0) return 0;
        return (double) hits(recs, relevant, k) / relevant.size();
    }

    /**
     * 이진 관련도 NDCG. DCG = Σ rel_i / log2(i + 1) (i 는 1부터),
     * IDCG = 정답을 맨 위부터 꽉 채웠을 때의 DCG. NDCG = DCG / IDCG ∈ [0, 1].
     */
    public static double ndcgAtK(List<Long> recs, Set<Long> relevant, int k) {
        if (relevant.isEmpty() || k <= 0) return 0; // k<=0 이면 IDCG=0 → 0/0=NaN 이 평균 전체를 오염시킨다

        double dcg = 0;
        for (int i = 0; i < Math.min(k, recs.size()); i++) {
            if (relevant.contains(recs.get(i))) dcg += 1.0 / log2(i + 2);
        }
        double idcg = 0;
        for (int i = 0; i < Math.min(k, relevant.size()); i++) idcg += 1.0 / log2(i + 2);
        return dcg / idcg;
    }

    public static double hitRateAtK(List<Long> recs, Set<Long> relevant, int k) {
        return hits(recs, relevant, k) > 0 ? 1.0 : 0.0;
    }

    public static double coverage(Collection<List<Long>> allRecs, int k, int catalogSize) {
        if (catalogSize <= 0 || k <= 0) return 0; // k<=0 이면 subList(0, 음수) 예외 (4단계 리뷰 #10)
        Set<Long> distinct = new HashSet<>();
        for (List<Long> recs : allRecs) distinct.addAll(recs.subList(0, Math.min(k, recs.size())));
        return (double) distinct.size() / catalogSize;
    }

    private static int hits(List<Long> recs, Set<Long> relevant, int k) {
        int h = 0;
        for (int i = 0; i < Math.min(k, recs.size()); i++) if (relevant.contains(recs.get(i))) h++;
        return h;
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }
}

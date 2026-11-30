package com.example.recsys.pipeline.eval;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** 손으로 계산한 값과 비교한다. 지표 구현이 틀리면 모든 모델 비교가 무의미해지므로 가장 먼저 테스트할 대상이다. */
class RankingMetricsTest {

    // 추천 [1,2,3,4,5], 정답 {2,5,9}  → 2번째, 5번째에 적중
    private final List<Long> recs = List.of(1L, 2L, 3L, 4L, 5L);
    private final Set<Long> rel = Set.of(2L, 5L, 9L);

    @Test
    void precisionAndRecall() {
        assertThat(RankingMetrics.precisionAtK(recs, rel, 5)).isEqualTo(2.0 / 5);
        assertThat(RankingMetrics.recallAtK(recs, rel, 5)).isEqualTo(2.0 / 3);
        assertThat(RankingMetrics.precisionAtK(recs, rel, 2)).isEqualTo(1.0 / 2);
        assertThat(RankingMetrics.recallAtK(recs, rel, 1)).isZero();
    }

    @Test
    void ndcgMatchesHandCalculation() {
        // DCG = 1/log2(3) + 1/log2(6),  IDCG(정답 3개, K=5) = 1/log2(2) + 1/log2(3) + 1/log2(4)
        double dcg = 1 / log2(3) + 1 / log2(6);
        double idcg = 1 + 1 / log2(3) + 1 / log2(4);
        assertThat(RankingMetrics.ndcgAtK(recs, rel, 5)).isCloseTo(dcg / idcg, within(1e-12));
    }

    @Test
    void ndcgIsOneForPerfectRankingAndOrderMatters() {
        assertThat(RankingMetrics.ndcgAtK(List.of(2L, 5L, 9L, 1L), rel, 3)).isCloseTo(1.0, within(1e-12));
        double top = RankingMetrics.ndcgAtK(List.of(2L, 1L, 3L), Set.of(2L), 3);
        double bottom = RankingMetrics.ndcgAtK(List.of(1L, 3L, 2L), Set.of(2L), 3);
        assertThat(top).isGreaterThan(bottom); // 정답이 위에 있을수록 높다
    }

    @Test
    void edgeCases() {
        assertThat(RankingMetrics.ndcgAtK(recs, Set.of(), 5)).isZero();
        assertThat(RankingMetrics.recallAtK(List.of(), rel, 5)).isZero();
        assertThat(RankingMetrics.precisionAtK(List.of(2L), rel, 5)).isEqualTo(1.0 / 5); // 적게 추천해도 분모는 K
        assertThat(RankingMetrics.hitRateAtK(recs, rel, 1)).isZero();
        assertThat(RankingMetrics.hitRateAtK(recs, rel, 2)).isEqualTo(1.0);
    }

    /** 리뷰 #9 회귀: k<=0 이면 NaN 이 아니라 0 (NaN 한 건이 전체 평균을 NaN 으로 만든다) */
    @Test
    void nonPositiveKIsZeroNotNaN() {
        assertThat(RankingMetrics.ndcgAtK(recs, rel, 0)).isZero();
        assertThat(RankingMetrics.recallAtK(recs, rel, 0)).isZero();
        assertThat(RankingMetrics.precisionAtK(recs, rel, -1)).isZero();
        assertThat(RankingMetrics.coverage(List.of(recs), 0, 10)).isZero();   // 4단계: 예전엔 IllegalArgumentException
        assertThat(RankingMetrics.coverage(List.of(recs), -1, 10)).isZero();
    }

    @Test
    void coverageCountsDistinctItemsInTopK() {
        var lists = List.of(List.of(1L, 2L, 3L), List.of(1L, 2L, 4L), List.of(5L, 6L, 7L));
        assertThat(RankingMetrics.coverage(lists, 2, 10)).isEqualTo(4.0 / 10); // {1,2,5,6}
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }
}

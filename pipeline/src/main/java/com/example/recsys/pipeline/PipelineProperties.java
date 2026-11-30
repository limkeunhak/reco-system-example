package com.example.recsys.pipeline;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * application.yml 의 pipeline.* 설정. 하이퍼파라미터를 코드에 박지 않고 설정으로 빼 두면
 * "파라미터만 바꿔서 다시 돌려보고 평가 비교" 하는 실험이 쉬워진다.
 */
@ConfigurationProperties(prefix = "pipeline")
public record PipelineProperties(
        String dataDir,
        String warehouseUrl,
        Generate generate,
        Transform transform,
        Train train,
        Evaluate evaluate,
        Publish publish) {

    public record Generate(int users, int items, int days, long seed, String endDate) {}

    /**
     * @param asOf 배치 기준 시각 (예: 2026-11-30T00:00:00). 비우면 실행 시각. 이 시각 이후 이벤트는 제외하고,
     *             test 기간 = [asOf - testDays, asOf). 같은 결과를 재현하려면 고정한다.
     */
    public record Transform(int testDays, double clickWeight, double purchaseWeight,
                            double decayDays, int popularityWindowDays, double popularityDecayDays, String asOf) {

        public java.time.LocalDateTime resolveAsOf() {
            return asOf == null || asOf.isBlank() ? java.time.LocalDateTime.now().withNano(0) : java.time.LocalDateTime.parse(asOf);
        }
    }

    public record Train(int topN, int similarN, int popularN, double cfShrinkage, Mf mf) {
        public record Mf(int factors, int epochs, double learningRate, double regularization, long seed) {}
    }

    public record Evaluate(int k) {}

    public record Publish(String gateAlgorithm, double minNdcg, boolean requireBeatBaseline,
                          int minPopularItems, double minUserCoverage, int keepVersions, int batchSize) {}
}

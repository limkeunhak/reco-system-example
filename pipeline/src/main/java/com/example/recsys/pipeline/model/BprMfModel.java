package com.example.recsys.pipeline.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 행렬분해 (Matrix Factorization) — BPR(Bayesian Personalized Ranking) 손실을 SGD 로 최적화.
 *
 * <p>유저 u 와 상품 i 를 각각 길이 F 의 벡터 p_u, q_i 로 표현하고 선호도를 내적으로 예측한다:
 * <pre>  x̂_ui = p_u · q_i + b_i </pre>
 * implicit feedback 에는 "싫어요" 가 없으므로 점수를 직접 맞히는 대신 "순서" 를 학습한다:
 * 유저가 반응한 상품 i 가 반응하지 않은 임의 상품 j 보다 점수가 높도록.
 * <pre>  maximize  Σ ln σ(x̂_ui − x̂_uj) − λ‖Θ‖² </pre>
 * 장점: 직접 같이 산 적이 없어도 "취향 공간" 에서 가까우면 추천된다 (Item-CF 보다 일반화).
 * 단점: 하이퍼파라미터에 민감하고, 학습 이력이 없는 유저/상품은 벡터가 없다(cold-start).
 *
 * <p>실무 대안: implicit ALS (Spark MLlib), LightFM, 두 타워(Two-Tower) 신경망 등.
 */
public final class BprMfModel {

    private final Map<Long, double[]> userVec = new HashMap<>();
    private final Map<Long, double[]> itemVec = new HashMap<>();
    private final Map<Long, Double> itemBias = new HashMap<>();

    public static BprMfModel train(TrainingData data, int factors, int epochs, double lr, double reg, long seed) {
        Random rnd = new Random(seed);
        List<Long> items = data.itemIds();
        int nItems = items.size();
        Map<Long, Integer> itemIdx = new HashMap<>();
        for (int k = 0; k < nItems; k++) itemIdx.put(items.get(k), k);

        List<Long> users = data.interactions().keySet().stream().sorted().toList();
        double[][] P = new double[users.size()][factors];
        double[][] Q = new double[nItems][factors];
        double[] B = new double[nItems];
        for (double[] row : P) for (int f = 0; f < factors; f++) row[f] = rnd.nextGaussian() * 0.1;
        for (double[] row : Q) for (int f = 0; f < factors; f++) row[f] = rnd.nextGaussian() * 0.1;

        // (유저 인덱스, 상품 인덱스) 양성 쌍 목록
        List<int[]> positives = new ArrayList<>();
        List<Set<Integer>> posSets = new ArrayList<>();
        for (int u = 0; u < users.size(); u++) {
            Set<Integer> s = new HashSet<>();
            List<int[]> mine = new ArrayList<>();   // 입력 순서 유지 (SGD 결과 재현성)
            for (long it : data.interactions().get(users.get(u)).keySet()) {
                Integer k = itemIdx.get(it);
                if (k != null && s.add(k)) mine.add(new int[]{u, k});
            }
            posSets.add(s);
            // 모든 상품과 상호작용한 유저는 "반응하지 않은 상품" 이 없어 음성 샘플을 뽑을 수 없다 (1단계 리뷰 #5).
            // 그대로 두면 아래 do-while 이 끝나지 않는다 → 학습 쌍에서 뺀다 (벡터는 초기값 그대로 남는다).
            if (s.size() < nItems) positives.addAll(mine);
        }

        for (int epoch = 0; epoch < epochs && !positives.isEmpty(); epoch++) {
            for (int step = 0; step < positives.size(); step++) {
                int[] pair = positives.get(rnd.nextInt(positives.size()));
                int u = pair[0], i = pair[1];
                int j;
                do { j = rnd.nextInt(nItems); } while (posSets.get(u).contains(j)); // 음성 샘플링
                double[] pu = P[u], qi = Q[i], qj = Q[j];
                double x = B[i] - B[j];
                for (int f = 0; f < factors; f++) x += pu[f] * (qi[f] - qj[f]);
                double g = 1.0 / (1.0 + Math.exp(x)); // = σ(−x), ln σ(x) 의 기울기
                for (int f = 0; f < factors; f++) {
                    double puf = pu[f];
                    pu[f] += lr * (g * (qi[f] - qj[f]) - reg * puf);
                    qi[f] += lr * (g * puf - reg * qi[f]);
                    qj[f] += lr * (-g * puf - reg * qj[f]);
                }
                B[i] += lr * (g - reg * B[i]);
                B[j] += lr * (-g - reg * B[j]);
            }
        }

        BprMfModel m = new BprMfModel();
        for (int u = 0; u < users.size(); u++) m.userVec.put(users.get(u), P[u]);
        for (int k = 0; k < nItems; k++) { m.itemVec.put(items.get(k), Q[k]); m.itemBias.put(items.get(k), B[k]); }
        return m;
    }

    /** model-server 가 실시간 재랭킹에 쓰도록 벡터를 내보낸다 (TrainStage → data/models/...). */
    public Map<Long, double[]> userVectors() {
        return userVec;
    }

    public Map<Long, double[]> itemVectors() {
        return itemVec;
    }

    public Map<Long, Double> itemBiases() {
        return itemBias;
    }

    public List<Scored> recommend(long userId, TrainingData data, int n) {
        double[] pu = userVec.get(userId);
        if (pu == null) return List.of(); // 학습 이력 없는 유저 → fallback
        List<Scored> out = new ArrayList<>();
        for (var e : itemVec.entrySet()) {
            if (!data.recommendable(userId, e.getKey())) continue;
            double s = itemBias.get(e.getKey());
            double[] q = e.getValue();
            for (int f = 0; f < q.length; f++) s += pu[f] * q[f];
            out.add(new Scored(e.getKey(), s));
        }
        return TopK.of(out, n);
    }
}

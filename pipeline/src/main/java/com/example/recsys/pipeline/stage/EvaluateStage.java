package com.example.recsys.pipeline.stage;

import com.example.recsys.pipeline.PipelineProperties;
import com.example.recsys.pipeline.eval.EvalResult;
import com.example.recsys.pipeline.eval.RankingMetrics;
import com.example.recsys.pipeline.support.Warehouse;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 5단계 evaluate: eval 모델(train 기간으로 학습)이 test 기간의 실제 클릭/구매를 얼마나 맞히는지 채점한다.
 *
 * <p>서빙과 같은 규칙을 적용해야 공정하다: 후보가 K개보다 적으면 인기도로 채우고(fallback),
 * 이미 보유한 1회성 상품/판매중지 상품은 뺀다. (단, API 의 카테고리 다양성 재정렬은 여기 반영하지 않았다 → 한계)
 *
 * <p>세그먼트: all = test 기간에 반응한 모든 유저, warm = 그중 train 기간 이력이 있는 유저,
 * cold = 이력이 없는 유저(신규). cold 유저는 개인화 모델도 결국 인기도로 채워지므로 점수가 같아야 정상이다.
 */
@Component
public class EvaluateStage implements Stage {

    private static final Logger log = LoggerFactory.getLogger(EvaluateStage.class);
    public static final List<String> MODELS = List.of("random", "popularity", "item_cf", "bpr_mf");

    private final Warehouse warehouse;
    private final int k;
    private final Path reportDir;

    public EvaluateStage(Warehouse warehouse, PipelineProperties props) {
        this.warehouse = warehouse;
        this.k = props.evaluate().k();
        this.reportDir = Path.of(props.dataDir(), "reports");
    }

    @Override
    public String name() {
        return "evaluate";
    }

    @Override
    public String run() throws Exception {
        var jdbc = warehouse.jdbc();
        Map<Long, Set<Long>> truth = new HashMap<>();
        jdbc.query("SELECT user_id, item_id FROM feat.test_ground_truth",
                rs -> { truth.computeIfAbsent(rs.getLong(1), x -> new HashSet<>()).add(rs.getLong(2)); });
        Set<Long> warmUsers = new HashSet<>(jdbc.queryForList("SELECT DISTINCT user_id FROM feat.user_item_interaction", Long.class));
        List<Long> popular = jdbc.queryForList("SELECT item_id FROM model.popular_eval ORDER BY rank_no", Long.class);
        // 평가 시점(cutoff)에 출시돼 있던 판매중 상품만 (random 베이스라인과 Coverage 분모). TrainingDataLoader 와 같은 기준
        List<Long> onSale = jdbc.queryForList("SELECT item_id FROM stg.items WHERE on_sale "
                + "AND released_at <= CAST((SELECT cutoff_ts FROM feat.split_info) AS DATE) ORDER BY item_id", Long.class);
        Map<Long, Set<Long>> owned = new HashMap<>();
        jdbc.query("SELECT user_id, item_id FROM feat.user_owned_item",
                rs -> { owned.computeIfAbsent(rs.getLong(1), x -> new HashSet<>()).add(rs.getLong(2)); });
        Map<String, Map<Long, List<Long>>> candidates = new HashMap<>();
        jdbc.query("SELECT algorithm, user_id, item_id FROM model.user_candidates_eval ORDER BY algorithm, user_id, rank_no",
                rs -> {
                    candidates.computeIfAbsent(rs.getString(1), x -> new HashMap<>())
                            .computeIfAbsent(rs.getLong(2), x -> new ArrayList<>()).add(rs.getLong(3));
                });

        List<Long> users = truth.keySet().stream().sorted().toList();
        List<EvalResult> results = new ArrayList<>();
        Random rnd = new Random(1);
        for (String model : MODELS) {
            Map<Long, List<Long>> recsByUser = new HashMap<>();
            for (long u : users) {
                Set<Long> ownedU = owned.getOrDefault(u, Set.of());
                List<Long> base = switch (model) {
                    case "random" -> { List<Long> s = new ArrayList<>(onSale); Collections.shuffle(s, rnd); yield s; }
                    case "popularity" -> List.of();
                    default -> candidates.getOrDefault(model, Map.of()).getOrDefault(u, List.of());
                };
                LinkedHashSet<Long> out = new LinkedHashSet<>();
                for (long it : base) { if (out.size() >= k) break; if (!ownedU.contains(it)) out.add(it); }
                for (long it : popular) { if (out.size() >= k) break; if (!ownedU.contains(it)) out.add(it); } // fallback 채우기
                recsByUser.put(u, new ArrayList<>(out));
            }
            for (String segment : List.of("all", "warm", "cold")) {
                List<Long> seg = users.stream().filter(u -> switch (segment) {
                    case "warm" -> warmUsers.contains(u);
                    case "cold" -> !warmUsers.contains(u);
                    default -> true;
                }).toList();
                results.add(score(model, segment, seg, recsByUser, truth, onSale.size()));
            }
        }
        save(results);
        String table = toMarkdown(results);
        log.info("\n{}", table);
        EvalResult best = results.stream().filter(r -> r.segment().equals("all"))
                .max((a, b) -> Double.compare(a.ndcg(), b.ndcg())).orElseThrow();
        return String.format("평가 유저 %d명 (warm %d), best NDCG@%d = %s %.4f, 리포트=%s",
                users.size(), users.stream().filter(warmUsers::contains).count(), k, best.algorithm(), best.ndcg(),
                reportDir.resolve("evaluation.md"));
    }

    private EvalResult score(String model, String segment, List<Long> users, Map<Long, List<Long>> recs,
                             Map<Long, Set<Long>> truth, int catalogSize) {
        double p = 0, r = 0, n = 0, h = 0;
        List<List<Long>> lists = new ArrayList<>();
        for (long u : users) {
            List<Long> rec = recs.get(u);
            Set<Long> rel = truth.get(u);
            p += RankingMetrics.precisionAtK(rec, rel, k);
            r += RankingMetrics.recallAtK(rec, rel, k);
            n += RankingMetrics.ndcgAtK(rec, rel, k);
            h += RankingMetrics.hitRateAtK(rec, rel, k);
            lists.add(rec);
        }
        int c = Math.max(1, users.size());
        return new EvalResult(model, segment, k, users.size(), p / c, r / c, n / c, h / c,
                RankingMetrics.coverage(lists, k, catalogSize));
    }

    private void save(List<EvalResult> results) throws Exception {
        var jdbc = warehouse.jdbc();
        jdbc.execute("CREATE SCHEMA IF NOT EXISTS model");
        jdbc.execute("CREATE OR REPLACE TABLE model.eval_result (algorithm VARCHAR, segment VARCHAR, k INTEGER, users INTEGER, "
                + "precision_at_k DOUBLE, recall_at_k DOUBLE, ndcg_at_k DOUBLE, hit_rate_at_k DOUBLE, coverage DOUBLE, evaluated_at TIMESTAMP)");
        for (EvalResult e : results) {
            jdbc.update("INSERT INTO model.eval_result VALUES (?,?,?,?,?,?,?,?,?, CURRENT_TIMESTAMP)",
                    e.algorithm(), e.segment(), e.k(), e.users(), e.precision(), e.recall(), e.ndcg(), e.hitRate(), e.coverage());
        }
        Files.createDirectories(reportDir);
        String md = "# 오프라인 평가 결과\n\n생성: " + LocalDateTime.now().withNano(0) + "\n\n" + toMarkdown(results);
        Files.writeString(reportDir.resolve("evaluation.md"), md, StandardCharsets.UTF_8);
        Files.writeString(reportDir.resolve("evaluation.json"),
                new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(results), StandardCharsets.UTF_8);
    }

    static String toMarkdown(List<EvalResult> results) {
        StringBuilder sb = new StringBuilder();
        for (String segment : List.of("all", "warm", "cold")) {
            List<EvalResult> seg = results.stream().filter(r -> r.segment().equals(segment)).toList();
            if (seg.isEmpty()) continue;
            int kk = seg.get(0).k();
            sb.append(String.format("### segment = %s (users=%d)%n%n", segment, seg.get(0).users()));
            sb.append(String.format("| model | Precision@%d | Recall@%d | NDCG@%d | HitRate@%d | Coverage |%n", kk, kk, kk, kk));
            sb.append("|---|---:|---:|---:|---:|---:|\n");
            for (EvalResult r : seg) {
                sb.append(String.format("| %s | %.4f | %.4f | %.4f | %.4f | %.3f |%n",
                        r.algorithm(), r.precision(), r.recall(), r.ndcg(), r.hitRate(), r.coverage()));
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}

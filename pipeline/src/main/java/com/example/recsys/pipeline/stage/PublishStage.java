package com.example.recsys.pipeline.stage;

import com.example.recsys.pipeline.PipelineProperties;
import com.example.recsys.pipeline.support.ModelFiles;
import com.example.recsys.pipeline.support.ServingModelRegistry;
import com.example.recsys.pipeline.support.Warehouse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 6단계 publish: serve 모델 결과를 서빙 DB 에 "새 버전" 으로 적재 → 검증 → 통과하면 활성 버전 전환.
 *
 * <pre>
 *  ① 스키마 보장, 상품 마스터/보유 상품 동기화
 *  ② model_version 에 STAGED 로 등록
 *  ③ 추천 결과 3종을 version 컬럼과 함께 적재 (기존 활성 버전은 그대로 서빙 중 = 무중단)
 *  ④ 검증: 건수 정합성, 커버리지, 참조 무결성, 오프라인 지표 게이트
 *  ⑤ 통과 → 모델 파일(data/models/&lt;version&gt;) 승격 → active_model_version 포인터를 한 트랜잭션으로 교체 (블루/그린 전환)
 *     실패 → FAILED 로 표시하고 포인터는 건드리지 않음 (이전 버전 계속 서빙), 종료 코드 3
 *  ⑥ 오래된 버전 데이터 정리 (롤백용으로 몇 개는 남긴다)
 * </pre>
 * API 서버는 몇 초마다 포인터를 폴링하므로 재시작 없이 새 버전으로 넘어간다.
 */
@Component
public class PublishStage implements Stage {

    private static final Logger log = LoggerFactory.getLogger(PublishStage.class);
    private static final DateTimeFormatter VERSION_FMT = DateTimeFormatter.ofPattern("'v'yyyyMMdd-HHmmss");

    private final Warehouse warehouse;
    private final JdbcTemplate serving;
    private final ServingModelRegistry registry;
    private final ModelFiles modelFiles;
    private final PipelineProperties.Publish cfg;
    private final ObjectMapper json = new ObjectMapper();

    public PublishStage(Warehouse warehouse, JdbcTemplate serving, ServingModelRegistry registry, ModelFiles modelFiles,
                        PipelineProperties props) {
        this.warehouse = warehouse;
        this.serving = serving;
        this.registry = registry;
        this.modelFiles = modelFiles;
        this.cfg = props.publish();
    }

    @Override
    public String name() {
        return "publish";
    }

    @Override
    public String run() throws Exception {
        // 선행 단계 확인: STAGED 를 등록하기 "전에" 한다 (예전엔 evaluate 없이 publish 하면 SQL 예외 + STAGED 고아가 남았다)
        requireWarehouseTables();
        registry.ensureSchema();
        String version = LocalDateTime.now().format(VERSION_FMT);

        // ① 마스터 동기화 (버전과 무관한 "현재 상태" 데이터)
        long items = copy("SELECT item_id, name, category, price, on_sale, one_time FROM stg.items",
                "INSERT INTO item (item_id, name, category, price, on_sale, one_time, updated_at) VALUES (?,?,?,?,?,?, CURRENT_TIMESTAMP) "
                        + "ON DUPLICATE KEY UPDATE name = VALUES(name), category = VALUES(category), price = VALUES(price), "
                        + "on_sale = VALUES(on_sale), one_time = VALUES(one_time), updated_at = CURRENT_TIMESTAMP", null);
        // 보유 상품은 지우지 않고 추가만 한다: API 가 실시간으로 넣은 구매를 배치가 덮어쓰면 안 되므로.
        long owned = copy("SELECT user_id, item_id, acquired_at FROM feat.user_owned_item_full",
                "INSERT INTO user_owned_item (user_id, item_id, acquired_at) VALUES (?,?,?) "
                        + "ON DUPLICATE KEY UPDATE acquired_at = acquired_at", null);

        // 유저 속성 (캠페인 대상 조건용). 버전과 무관한 최신 상태.
        long profiles = copy("SELECT user_id, level, pay_tier, signup_date FROM raw.users",
                "INSERT INTO user_profile (user_id, level, pay_tier, signup_date, updated_at) VALUES (?,?,?,?, CURRENT_TIMESTAMP) "
                        + "ON DUPLICATE KEY UPDATE level = VALUES(level), pay_tier = VALUES(pay_tier), signup_date = VALUES(signup_date), "
                        + "updated_at = CURRENT_TIMESTAMP", null);

        // ② 버전 등록
        String metrics = json.writeValueAsString(warehouse.jdbc().queryForList(
                "SELECT algorithm, ndcg_at_k, precision_at_k, recall_at_k, coverage FROM model.eval_result WHERE segment = 'all'"));
        serving.update("INSERT INTO model_version (version, status, created_at, metrics_json) VALUES (?, 'STAGED', CURRENT_TIMESTAMP, ?)",
                version, metrics);

        // ③④ 적재 + 검증. 도중에 예외가 나면 FAILED 처리 + 행 삭제 후 다시 던진다 (반쯤 적재된 STAGED 가 남지 않게)
        List<String> failures;
        long pop, sim, cand;
        try {
            pop = copy("SELECT rank_no, item_id, score FROM model.popular_serve",
                    "INSERT INTO rec_popular_item (model_version, rank_no, item_id, score) VALUES (?,?,?,?)", version);
            sim = copy("SELECT item_id, rank_no, similar_item_id, score FROM model.item_similarity_serve",
                    "INSERT INTO rec_item_similarity (model_version, item_id, rank_no, similar_item_id, score) VALUES (?,?,?,?,?)", version);
            cand = copy("SELECT algorithm, user_id, rank_no, item_id, score FROM model.user_candidates_serve",
                    "INSERT INTO rec_user_candidate (model_version, algorithm, user_id, rank_no, item_id, score) VALUES (?,?,?,?,?,?)", version);
            log.info("  적재 완료 version={} item={} owned={} profile={} popular={} similarity={} candidates={}", version, items, owned, profiles, pop, sim, cand);

            failures = validate(version, pop, sim, cand);
        } catch (RuntimeException e) {
            registry.markFailed(version, "적재/검증 중 오류: " + e);
            throw e;
        }
        if (!failures.isEmpty()) {
            registry.markFailed(version, String.join(" / ", failures));
            registry.cleanup(cfg.keepVersions());
            throw new StageFailedException("검증 실패로 " + version + " 은 배포하지 않습니다. 현재 활성 버전 유지 = "
                    + registry.activeVersion().orElse("(없음)") + " | 사유: " + failures);
        }

        // ⑤ 모델 파일을 버전 디렉터리로 올린 뒤 전환 (model-server 가 새 버전을 요청받기 전에 파일이 있어야 한다)
        // 승격·전환 도중 예외도 FAILED 로 처리한다 (4단계 리뷰 #10). 예전엔 이 구간 예외가 try 밖이라 STAGED 가 남았다.
        // activate 의 DB 전환은 한 트랜잭션이라, 여기서 예외가 나면 포인터는 바뀌지 않은 상태다.
        String previous;
        try {
            boolean modelFile = modelFiles.promoteStaging(version);
            if (!modelFile) log.warn("  data/models/staging 이 없어 model-server 용 파일을 만들지 않았습니다 (train 을 먼저 실행)");
            previous = registry.activate(version, "publish");
        } catch (RuntimeException e) {
            if (registry.activeVersion().filter(version::equals).isEmpty()) registry.markFailed(version, "승격/전환 중 오류: " + e);
            throw e;
        }
        // ⑥ 정리
        int purged = registry.cleanup(cfg.keepVersions());
        return String.format("새 활성 버전=%s (이전=%s), 정리된 과거 버전=%d", version, previous, purged);
    }

    /** 배포 전 검증. 실패 사유 목록을 돌려준다 (비어 있으면 통과). */
    List<String> validate(String version, long pop, long sim, long cand) {
        List<String> failures = new ArrayList<>();

        // (a) 건수 정합성: 웨어하우스에서 읽은 만큼 서빙 DB 에 들어갔는가 (적재 중 일부 유실 감지)
        Map<String, long[]> counts = new LinkedHashMap<>();
        counts.put("rec_popular_item", new long[]{pop, countVersion("rec_popular_item", version)});
        counts.put("rec_item_similarity", new long[]{sim, countVersion("rec_item_similarity", version)});
        counts.put("rec_user_candidate", new long[]{cand, countVersion("rec_user_candidate", version)});
        counts.forEach((t, c) -> { if (c[0] != c[1]) failures.add(t + " 건수 불일치 " + c[0] + " != " + c[1]); });

        // (b) 인기 목록 최소 개수: fallback 이 비면 서비스 장애다
        if (pop < cfg.minPopularItems()) failures.add("인기 상품 " + pop + "개 < 최소 " + cfg.minPopularItems());

        // (c) 유저 커버리지: 이력이 있는 유저 대부분이 개인화 후보를 가져야 한다
        long trainedUsers = warehouse.jdbc().queryForObject("SELECT COUNT(DISTINCT user_id) FROM feat.user_item_interaction_full", Long.class);
        Long servedUsers = serving.queryForObject(
                "SELECT COUNT(DISTINCT user_id) FROM rec_user_candidate WHERE model_version = ? AND algorithm = ?",
                Long.class, version, cfg.gateAlgorithm());
        double coverage = trainedUsers == 0 ? 0 : (double) servedUsers / trainedUsers;
        if (coverage < cfg.minUserCoverage())
            failures.add(String.format("유저 커버리지 %.3f < %.3f", coverage, cfg.minUserCoverage()));

        // (d) 참조 무결성: 후보에 상품 마스터에 없는 상품이 있으면 안 된다
        Long orphan = serving.queryForObject("SELECT COUNT(*) FROM rec_user_candidate c LEFT JOIN item i ON i.item_id = c.item_id "
                + "WHERE c.model_version = ? AND i.item_id IS NULL", Long.class, version);
        if (orphan != null && orphan > 0) failures.add("마스터에 없는 상품을 가리키는 후보 " + orphan + "건");

        // (e) 품질 게이트: 오프라인 지표가 기준 이상이고 베이스라인보다 나쁘지 않아야 한다
        Map<String, Double> ndcg = new LinkedHashMap<>();
        warehouse.jdbc().query("SELECT algorithm, ndcg_at_k FROM model.eval_result WHERE segment = 'all'",
                rs -> { ndcg.put(rs.getString(1), rs.getDouble(2)); });
        Double gate = ndcg.get(cfg.gateAlgorithm());
        Double base = ndcg.get("popularity");
        if (gate == null) {
            failures.add("평가 결과에 " + cfg.gateAlgorithm() + " 가 없음 (evaluate 단계를 먼저 실행)");
        } else {
            if (gate < cfg.minNdcg()) failures.add(String.format("%s NDCG %.4f < 기준 %.4f", cfg.gateAlgorithm(), gate, cfg.minNdcg()));
            if (cfg.requireBeatBaseline() && base != null && gate < base)
                failures.add(String.format("%s NDCG %.4f < popularity %.4f", cfg.gateAlgorithm(), gate, base));
        }
        log.info("  검증: coverage={} ndcg={} → {}", String.format("%.3f", coverage), ndcg, failures.isEmpty() ? "통과" : failures);
        return failures;
    }

    private long countVersion(String table, String version) {
        Long n = serving.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE model_version = ?", Long.class, version);
        return n == null ? 0 : n;
    }

    /**
     * 웨어하우스 SELECT 결과를 스트리밍으로 읽어 서빙 DB 에 batch insert.
     * 전부 메모리에 올리지 않고 batchSize 단위로 흘려보낸다 (수백만 행이어도 메모리 일정).
     * prefix 가 있으면 각 행 맨 앞에 붙인다 (model_version).
     */
    private long copy(String select, String insert, Object prefix) {
        List<Object[]> buf = new ArrayList<>(cfg.batchSize());
        long[] total = {0};
        warehouse.jdbc().query(select, rs -> {
            int cols = rs.getMetaData().getColumnCount();
            int off = prefix == null ? 0 : 1;
            Object[] row = new Object[cols + off];
            if (prefix != null) row[0] = prefix;
            for (int c = 1; c <= cols; c++) row[c - 1 + off] = rs.getObject(c);
            buf.add(row);
            if (buf.size() >= cfg.batchSize()) { serving.batchUpdate(insert, buf); total[0] += buf.size(); buf.clear(); }
        });
        if (!buf.isEmpty()) { serving.batchUpdate(insert, buf); total[0] += buf.size(); }
        return total[0];
    }

    private void requireWarehouseTables() {
        List<String> missing = new ArrayList<>();
        for (String t : List.of("popular_serve", "item_similarity_serve", "user_candidates_serve", "eval_result")) {
            Long n = warehouse.jdbc().queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'model' AND table_name = ?", Long.class, t);
            if (n == null || n == 0) missing.add("model." + t);
        }
        if (!missing.isEmpty()) {
            throw new StageFailedException("publish 에 필요한 테이블이 없습니다 " + missing + " → train, evaluate 단계를 먼저 실행하세요");
        }
    }
}

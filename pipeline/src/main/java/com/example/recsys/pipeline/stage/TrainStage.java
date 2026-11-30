package com.example.recsys.pipeline.stage;

import com.example.recsys.pipeline.PipelineProperties;
import com.example.recsys.pipeline.model.BprMfModel;
import com.example.recsys.pipeline.model.ItemCfModel;
import com.example.recsys.pipeline.model.PopularityModel;
import com.example.recsys.pipeline.model.Scored;
import com.example.recsys.pipeline.model.TrainingData;
import com.example.recsys.pipeline.support.ModelFiles;
import com.example.recsys.pipeline.support.TrainingDataLoader;
import com.example.recsys.pipeline.support.Warehouse;
import org.duckdb.DuckDBAppender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.util.List;

/**
 * 4단계 train: 세 모델을 학습하고 결과(추천 후보, 유사도, 인기 목록)를 웨어하우스 model 스키마에 저장한다.
 *
 * <p>같은 학습을 두 번 한다.
 * <ul>
 *   <li><b>eval</b>: train 기간 데이터만으로 학습 → evaluate 단계에서 test 기간으로 채점</li>
 *   <li><b>serve</b>: 전체 기간으로 다시 학습 → publish 단계에서 서빙 DB 로 배포</li>
 * </ul>
 * 평가가 끝난 "설정(하이퍼파라미터)" 을 믿고, 최신 데이터까지 넣어 다시 학습하는 게 일반적인 운영 방식이다.
 * (eval 모델을 그대로 배포하면 최근 14일 트렌드를 놓친다)
 *
 * <p>모델 결과를 "미리 계산해서 테이블로 저장" 하는 방식을 배치 추천(batch/offline inference)이라 한다.
 * 서빙은 조회만 하면 되니 빠르고 안정적이다. 대신 실시간 행동은 다음 배치까지 반영되지 않는다.
 */
@Component
public class TrainStage implements Stage {

    private static final Logger log = LoggerFactory.getLogger(TrainStage.class);
    public static final List<String> ALGORITHMS = List.of("item_cf", "bpr_mf");

    private final Warehouse warehouse;
    private final TrainingDataLoader loader;
    private final PipelineProperties.Train cfg;
    private final ModelFiles modelFiles;

    public TrainStage(Warehouse warehouse, TrainingDataLoader loader, PipelineProperties props, ModelFiles modelFiles) {
        this.warehouse = warehouse;
        this.loader = loader;
        this.cfg = props.train();
        this.modelFiles = modelFiles;
    }

    @Override
    public String name() {
        return "train";
    }

    @Override
    public String run() throws SQLException {
        warehouse.jdbc().execute("CREATE SCHEMA IF NOT EXISTS model");
        String eval = trainAndSave("eval", "");
        String serve = trainAndSave("serve", "_full");
        return "eval{" + eval + "} serve{" + serve + "}";
    }

    private String trainAndSave(String variant, String featureSuffix) throws SQLException {
        long t0 = System.currentTimeMillis();
        TrainingData data = loader.load(featureSuffix);

        List<Scored> popular = PopularityModel.train(data, cfg.popularN());
        ItemCfModel cf = ItemCfModel.train(data, cfg.cfShrinkage());
        long tCf = System.currentTimeMillis();
        var mf = cfg.mf();
        BprMfModel bpr = BprMfModel.train(data, mf.factors(), mf.epochs(), mf.learningRate(), mf.regularization(), mf.seed());
        long tMf = System.currentTimeMillis();
        log.info("  [{}] 학습: 유저 {}명, 상호작용 {}건 | item_cf {}ms, bpr_mf {}ms", variant, data.interactions().size(),
                data.interactions().values().stream().mapToInt(java.util.Map::size).sum(), tCf - t0, tMf - tCf);

        var jdbc = warehouse.jdbc();
        jdbc.execute("CREATE OR REPLACE TABLE model.popular_" + variant + " (rank_no INTEGER, item_id BIGINT, score DOUBLE)");
        jdbc.execute("CREATE OR REPLACE TABLE model.item_similarity_" + variant
                + " (item_id BIGINT, rank_no INTEGER, similar_item_id BIGINT, score DOUBLE)");
        jdbc.execute("CREATE OR REPLACE TABLE model.user_candidates_" + variant
                + " (algorithm VARCHAR, user_id BIGINT, rank_no INTEGER, item_id BIGINT, score DOUBLE)");

        try (DuckDBAppender app = warehouse.appender("model", "popular_" + variant)) {
            int r = 0;
            for (Scored s : popular) { app.beginRow(); app.append(++r); app.append(s.itemId()); app.append(s.score()); app.endRow(); }
        }
        long simRows = 0;
        try (DuckDBAppender app = warehouse.appender("model", "item_similarity_" + variant)) {
            for (long itemId : data.itemIds()) {
                int r = 0;
                for (Scored s : cf.similarItems(itemId, cfg.similarN())) {
                    app.beginRow(); app.append(itemId); app.append(++r); app.append(s.itemId()); app.append(s.score()); app.endRow();
                    simRows++;
                }
            }
        }
        long candRows = 0;
        try (DuckDBAppender app = warehouse.appender("model", "user_candidates_" + variant)) {
            for (long userId : data.interactions().keySet().stream().sorted().toList()) {
                candRows += append(app, "item_cf", userId, cf.recommend(userId, data, cfg.topN()));
                candRows += append(app, "bpr_mf", userId, bpr.recommend(userId, data, cfg.topN()));
            }
        }
        String exported = "";
        if (variant.equals("serve")) {
            // 서빙용 BPR 벡터를 model-server 가 읽을 파일로 내보낸다. 버전 번호는 publish 가 붙인다 (staging → v...)
            var path = modelFiles.writeStaging(bpr, mf.factors());
            exported = " modelFile=" + path;
        }
        return String.format("popular=%d similarity=%d candidates=%d%s", popular.size(), simRows, candRows, exported);
    }

    private static int append(DuckDBAppender app, String algo, long userId, List<Scored> recs) throws SQLException {
        int r = 0;
        for (Scored s : recs) {
            app.beginRow(); app.append(algo); app.append(userId); app.append(++r); app.append(s.itemId()); app.append(s.score()); app.endRow();
        }
        return r;
    }
}

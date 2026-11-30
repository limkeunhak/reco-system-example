package com.example.recsys.pipeline.stage;

import com.example.recsys.pipeline.PipelineProperties;
import com.example.recsys.pipeline.support.Warehouse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/** 3단계 transform: SQL 로 정제·집계해 피처/학습 테이블을 만든다. SQL 은 resources/sql/transform_*.sql */
@Component
public class TransformStage implements Stage {

    private static final Logger log = LoggerFactory.getLogger(TransformStage.class);

    private final Warehouse warehouse;
    private final PipelineProperties.Transform cfg;

    public TransformStage(Warehouse warehouse, PipelineProperties props) {
        this.warehouse = warehouse;
        this.cfg = props.transform();
    }

    @Override
    public String name() {
        return "transform";
    }

    @Override
    public String run() {
        String asOf = cfg.resolveAsOf().toString().replace('T', ' ');
        warehouse.runScript("sql/transform_clean.sql", Map.of("testDays", cfg.testDays(), "asOf", asOf));

        Map<String, Object> common = new HashMap<>();
        common.put("clickWeight", cfg.clickWeight());
        common.put("purchaseWeight", cfg.purchaseWeight());
        common.put("decayDays", cfg.decayDays());
        common.put("popularityWindowDays", cfg.popularityWindowDays());
        common.put("popularityDecayDays", cfg.popularityDecayDays());

        // 평가용 (train 기간만)
        Map<String, Object> evalParams = new HashMap<>(common);
        evalParams.put("suffix", "");
        evalParams.put("eventsTable", "feat.train_events");
        evalParams.put("refTsColumn", "cutoff_ts");
        warehouse.runScript("sql/transform_features.sql", evalParams);

        // 서빙용 (전체 기간)
        Map<String, Object> fullParams = new HashMap<>(common);
        fullParams.put("suffix", "_full");
        fullParams.put("eventsTable", "stg.events");
        fullParams.put("refTsColumn", "as_of_ts");
        warehouse.runScript("sql/transform_features.sql", fullParams);

        var jdbc = warehouse.jdbc();
        var split = jdbc.queryForMap("SELECT CAST(as_of_ts AS VARCHAR) a, CAST(cutoff_ts AS VARCHAR) c, CAST(max_ts AS VARCHAR) m FROM feat.split_info");
        // 무엇이 들어오고 무엇이 빠졌는지 숫자로 남긴다 (조용히 사라지는 데이터가 없게)
        var stats = jdbc.queryForMap("""
                SELECT COUNT(*) FILTER (WHERE source = 'api') AS api_events,
                       COUNT(*) FILTER (WHERE is_new_user) AS new_user_events,
                       COUNT(DISTINCT user_id) FILTER (WHERE is_new_user) AS new_users,
                       COUNT(*) FILTER (WHERE experiment_group IS NOT NULL) AS attributed
                FROM stg.events""");
        Long future = jdbc.queryForObject("SELECT COUNT(*) FROM raw.events WHERE ts >= TIMESTAMP '" + asOf + "'", Long.class);
        log.info("  기준 시각 as-of={} (test 기간 {} ~ as-of), 이후 이벤트 {}건 제외 | API 이벤트 {}건 (실험군 귀속 {}건) | "
                        + "유저 마스터에 없는 신규 유저 {}명의 이벤트 {}건 포함",
                split.get("a"), split.get("c"), future, stats.get("api_events"), stats.get("attributed"),
                stats.get("new_users"), stats.get("new_user_events"));
        return String.format("stg.events=%d (raw 대비 %d건 정제) | 분할점=%s (as-of=%s, 데이터 max=%s) train=%d test=%d | interaction=%d(full %d) ground_truth=%d",
                warehouse.count("stg.events"), warehouse.count("raw.events") - warehouse.count("stg.events"),
                split.get("c"), split.get("a"), split.get("m"),
                warehouse.count("feat.train_events"), warehouse.count("feat.test_events"),
                warehouse.count("feat.user_item_interaction"), warehouse.count("feat.user_item_interaction_full"),
                warehouse.count("feat.test_ground_truth"));
    }
}

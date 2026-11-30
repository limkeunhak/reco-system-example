package com.example.recsys.pipeline;

import com.example.recsys.pipeline.stage.EvaluateStage;
import com.example.recsys.pipeline.stage.GenerateStage;
import com.example.recsys.pipeline.stage.IngestStage;
import com.example.recsys.pipeline.stage.PublishStage;
import com.example.recsys.pipeline.stage.StageFailedException;
import com.example.recsys.pipeline.stage.TrainStage;
import com.example.recsys.pipeline.stage.TransformStage;
import com.example.recsys.pipeline.support.ModelFiles;
import com.example.recsys.pipeline.support.ServingModelRegistry;
import com.example.recsys.pipeline.support.Warehouse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 파이프라인 핵심 단계 통합 테스트 (1단계 리뷰 #10). 인메모리 DuckDB + 인메모리 H2, 작은 합성 데이터.
 *
 * 한 흐름으로 확인한다: generate → ingest → (테스트용 이벤트 주입) → transform → train → evaluate → publish ×2 → 게이트 실패 → rollback.
 *  - 누수: 평가용 피처에 test 기간 이벤트가 섞이지 않는다 / 평가용 후보에 분할 후 출시 상품이 없다 (#6)
 *  - as-of: 기준 시각 이후(미래) 이벤트는 제외된다 (#3)
 *  - 신규 유저: 유저 마스터에 없는 유저의 이벤트가 학습에 들어가고 후보가 생긴다 (#4)
 *  - publish: evaluate 없이 실행하면 STAGED 를 만들지 않고 안내 메시지로 실패 / 게이트 통과·실패 / 실패 버전 데이터 정리 / 롤백 (#7)
 */
@SpringBootTest(properties = {
        "pipeline.warehouse-url=jdbc:duckdb:",
        "spring.datasource.url=jdbc:h2:mem:pipelinetest;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "pipeline.generate.users=300",
        "pipeline.generate.items=60",
        "pipeline.generate.days=40",
        "pipeline.generate.end-date=2026-11-30",
        "pipeline.transform.as-of=2026-11-30T00:00:00",
        "pipeline.train.mf.epochs=5",
        "pipeline.publish.min-ndcg=0.0",
        "pipeline.publish.require-beat-baseline=false",
        "pipeline.publish.min-popular-items=10",
        "pipeline.publish.keep-versions=1"
})
class PipelineIntegrationTest {

    @TempDir
    static Path dataDir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("pipeline.data-dir", () -> dataDir.toString());
    }

    static final long NEW_USER = 990_001L;

    @Autowired GenerateStage generate;
    @Autowired IngestStage ingest;
    @Autowired TransformStage transform;
    @Autowired TrainStage train;
    @Autowired EvaluateStage evaluate;
    @Autowired PublishStage publish;
    @Autowired ServingModelRegistry registry;
    @Autowired Warehouse warehouse;
    @Autowired JdbcTemplate serving;
    @Autowired ModelFiles modelFiles;
    @Autowired PipelineProperties props;

    private long wh(String sql) {
        Long n = warehouse.jdbc().queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }

    /**
     * recommend-api(FileEventSink) 가 쓰는 것과 같은 JSONL 을 만든다 (4단계 리뷰 #10: 예전엔 raw.events 에 직접 INSERT 해서
     * ingest_api_events.sql 의 JSON 파싱·컬럼 매핑이 검증되지 않았다). 2단계 형식(귀속 필드 없음) 줄도 섞어 NULL 처리를 확인한다.
     */
    private void writeApiEvents() throws Exception {
        Path dir = dataDir.resolve("raw/api-events");
        Files.createDirectories(dir);
        String attr = ",\"slot\":\"shop_main\",\"request_id\":\"shop-t\",\"model_version\":\"v0\",\"experiment_group\":\"treatment\",\"position\":2,\"source\":\"item_cf\"}";
        Files.writeString(dir.resolve("events-2026-11-12.jsonl"), String.join("\n",
                "{\"event_id\":\"t-new-1\",\"ts\":\"2026-11-10 10:00:00\",\"user_id\":" + NEW_USER + ",\"item_id\":1,\"event_type\":\"click\"" + attr,
                "{\"event_id\":\"t-new-2\",\"ts\":\"2026-11-12 10:00:00\",\"user_id\":" + NEW_USER + ",\"item_id\":2,\"event_type\":\"purchase\"" + attr,
                "{\"event_id\":\"t-legacy\",\"ts\":\"2026-11-11 10:00:00\",\"user_id\":5,\"item_id\":3,\"event_type\":\"click\",\"slot\":\"shop_main\",\"request_id\":\"r-old\"}",
                "{\"event_id\":\"t-asof\",\"ts\":\"2026-11-30 00:00:00\",\"user_id\":1,\"item_id\":1,\"event_type\":\"click\"}",
                "{\"event_id\":\"t-future\",\"ts\":\"2026-12-05 10:00:00\",\"user_id\":1,\"item_id\":1,\"event_type\":\"click\"}") + "\n");
    }

    @Test
    void fullFlowWithLeakageNewUserAsOfAndPublishGates() throws Exception {
        generate.run();
        // 신규 유저(마스터에 없음)가 학습 기간에 상품 1, 2 를 클릭/구매 + as-of 정각 이벤트 + 미래 이벤트 + 2단계 형식 이벤트
        writeApiEvents();
        ingest.run();
        assertThat(wh("SELECT COUNT(*) FROM raw.events WHERE source = 'api'")).isEqualTo(5);
        assertThat(wh("SELECT COUNT(*) FROM raw.events WHERE event_id = 't-legacy' AND position IS NULL AND rec_source IS NULL "
                + "AND request_id = 'r-old'")).isEqualTo(1);

        // evaluate 없이 publish → STAGED 를 만들지 않고 안내와 함께 실패 (#7)
        assertThatThrownBy(() -> publish.run()).isInstanceOf(StageFailedException.class).hasMessageContaining("evaluate");

        transform.run();

        // as-of 이후 이벤트 제외 (#3)
        assertThat(wh("SELECT COUNT(*) FROM stg.events WHERE event_id = 't-future'")).isZero();
        // 반열린 구간: as-of 정각 이벤트도 제외 (4단계 리뷰 #9)
        assertThat(wh("SELECT COUNT(*) FROM stg.events WHERE event_id = 't-asof'")).isZero();
        assertThat(wh("SELECT COUNT(*) FROM stg.events WHERE ts > TIMESTAMP '2026-11-30 00:00:00'")).isZero();
        assertThat(warehouse.jdbc().queryForObject("SELECT CAST(cutoff_ts AS VARCHAR) FROM feat.split_info", String.class))
                .startsWith("2026-11-16 00:00:00");

        // 신규 유저 이벤트 유지 + 귀속 컬럼이 웨어하우스까지 (#4, 3단계)
        assertThat(wh("SELECT COUNT(*) FROM stg.events WHERE user_id = " + NEW_USER + " AND is_new_user")).isEqualTo(2);
        assertThat(wh("SELECT COUNT(*) FROM stg.events WHERE event_id = 't-new-1' AND experiment_group = 'treatment' "
                + "AND position = 2 AND rec_source = 'item_cf' AND request_id = 'shop-t'")).isEqualTo(1);
        assertThat(wh("SELECT COUNT(*) FROM feat.user_item_interaction WHERE user_id = " + NEW_USER)).isEqualTo(2);

        // 누수 방지: 평가용 피처의 마지막 행동은 cutoff 이전, 서빙용은 cutoff 이후까지 (#10)
        assertThat(warehouse.jdbc().queryForObject("SELECT MAX(last_ts) < (SELECT cutoff_ts FROM feat.split_info) FROM feat.user_item_interaction", Boolean.class)).isTrue();
        assertThat(warehouse.jdbc().queryForObject("SELECT MAX(last_ts) >= (SELECT cutoff_ts FROM feat.split_info) FROM feat.user_item_interaction_full", Boolean.class)).isTrue();
        // test 기간에만 반응한 (유저, 상품) 쌍은 평가용 피처에 없다
        assertThat(wh("""
                SELECT COUNT(*) FROM feat.user_item_interaction f
                JOIN (SELECT user_id, item_id FROM feat.test_events WHERE event_type IN ('click','purchase')
                      EXCEPT SELECT user_id, item_id FROM feat.train_events WHERE event_type IN ('click','purchase')) t
                  ON t.user_id = f.user_id AND t.item_id = f.item_id""")).isZero();

        train.run();
        // 평가용 후보에 분할 시점 이후 출시 상품이 없다 (#6)
        assertThat(wh("SELECT COUNT(*) FROM stg.items WHERE released_at > DATE '2026-11-16'")).isPositive();
        assertThat(wh("SELECT COUNT(*) FROM model.user_candidates_eval c JOIN stg.items i ON i.item_id = c.item_id "
                + "WHERE i.released_at > DATE '2026-11-16'")).isZero();
        // 신규 유저도 다음 배치에서 개인화 후보가 생긴다 (#4)
        assertThat(wh("SELECT COUNT(*) FROM model.user_candidates_serve WHERE user_id = " + NEW_USER + " AND algorithm = 'item_cf'")).isPositive();

        evaluate.run();

        // publish 1: 통과 → 활성 + 모델 파일 + 신규 유저 후보가 서빙 DB 에
        publish.run();
        String v1 = registry.activeVersion().orElseThrow();
        assertThat(Files.readString(dataDir.resolve("models/CURRENT")).trim()).isEqualTo(v1);
        assertThat(serving.queryForObject("SELECT COUNT(*) FROM rec_user_candidate WHERE model_version = ? AND user_id = ?",
                Long.class, v1, NEW_USER)).isPositive();

        Thread.sleep(1100); // 버전 이름이 초 단위라 겹치지 않게
        publish.run();
        String v2 = registry.activeVersion().orElseThrow();
        assertThat(v2).isNotEqualTo(v1);

        // 게이트 실패: 같은 빈(warehouse, serving)으로 기준만 높인 PublishStage
        var strict = new PipelineProperties(props.dataDir(), props.warehouseUrl(), props.generate(), props.transform(), props.train(),
                props.evaluate(), new PipelineProperties.Publish("item_cf", 0.99, true, 10, 0.9, 1, 500));
        Thread.sleep(1100);
        assertThatThrownBy(() -> new PublishStage(warehouse, serving, registry, modelFiles, strict).run())
                .isInstanceOf(StageFailedException.class).hasMessageContaining("NDCG");
        assertThat(registry.activeVersion()).contains(v2);  // 이전 버전 유지
        String failed = serving.queryForObject("SELECT version FROM model_version WHERE status = 'FAILED'", String.class);
        assertThat(serving.queryForObject("SELECT COUNT(*) FROM rec_user_candidate WHERE model_version = ?", Long.class, failed)).isZero();
        assertThat(serving.queryForObject("SELECT COUNT(*) FROM model_version WHERE status = 'STAGED'", Long.class)).isZero();

        // 롤백 (한 트랜잭션): v2 → v1, 파일 포인터도 따라간다
        assertThat(registry.rollback()).isEqualTo(v1);
        assertThat(registry.activeVersion()).contains(v1);
        assertThat(Files.readString(dataDir.resolve("models/CURRENT")).trim()).isEqualTo(v1);

        // 승격 단계 예외도 FAILED 로 정리하고 활성 버전은 그대로 (4단계 리뷰 #10)
        Files.writeString(dataDir.resolve("models/staging/bpr_mf.json"), "{broken");
        Thread.sleep(1100);
        assertThatThrownBy(() -> publish.run()).isInstanceOf(RuntimeException.class);
        assertThat(registry.activeVersion()).contains(v1);
        assertThat(serving.queryForObject("SELECT COUNT(*) FROM model_version WHERE status = 'STAGED'", Long.class)).isZero();
        assertThat(serving.queryForObject("SELECT COUNT(*) FROM model_version WHERE status = 'FAILED' AND note LIKE '승격/전환 중 오류%'", Long.class)).isEqualTo(1);

        // 고아 STAGED 는 cleanup 이 FAILED 로 정리한다 (publish 도중 프로세스가 죽은 경우)
        serving.update("INSERT INTO model_version (version, status, created_at) VALUES ('v-orphan', 'STAGED', ?)", LocalDateTime.now());
        serving.update("INSERT INTO rec_popular_item (model_version, rank_no, item_id, score) VALUES ('v-orphan', 1, 1, 1.0)");
        registry.cleanup(1);
        assertThat(serving.queryForObject("SELECT status FROM model_version WHERE version = 'v-orphan'", String.class)).isEqualTo("FAILED");
        assertThat(serving.queryForObject("SELECT COUNT(*) FROM rec_popular_item WHERE model_version = 'v-orphan'", Long.class)).isZero();
        // 활성(v1)과 직전(v2)은 keep=1 이어도 지우지 않는다
        assertThat(serving.queryForObject("SELECT COUNT(*) FROM rec_popular_item WHERE model_version IN (?, ?)", Long.class, v1, v2))
                .isGreaterThanOrEqualTo(20);
    }
}

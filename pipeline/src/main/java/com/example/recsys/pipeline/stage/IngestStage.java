package com.example.recsys.pipeline.stage;

import com.example.recsys.pipeline.PipelineProperties;
import com.example.recsys.pipeline.support.Warehouse;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

/** 2단계 ingest: data/raw/** 파일을 DuckDB raw 스키마로 적재한다. SQL 은 resources/sql/ingest*.sql 참고. */
@Component
public class IngestStage implements Stage {

    private final Warehouse warehouse;
    private final Path rawDir;

    public IngestStage(Warehouse warehouse, PipelineProperties props) {
        this.warehouse = warehouse;
        this.rawDir = Path.of(props.dataDir(), "raw");
    }

    @Override
    public String name() {
        return "ingest";
    }

    @Override
    public String run() throws IOException {
        if (!Files.exists(rawDir.resolve("events"))) {
            throw new StageFailedException("원천 로그가 없습니다. 먼저 generate 단계를 실행하세요: " + rawDir.resolve("events"));
        }
        warehouse.runScript("sql/ingest.sql", Map.of("rawDir", rawDir.toString()));

        long apiEvents = 0;
        Path apiDir = rawDir.resolve("api-events");
        if (hasFiles(apiDir, ".jsonl")) {
            long before = warehouse.count("raw.events");
            warehouse.runScript("sql/ingest_api_events.sql", Map.of("apiEventsDir", apiDir.toString()));
            apiEvents = warehouse.count("raw.events") - before;
        }
        return String.format("raw.users=%d raw.items=%d raw.events=%d (그중 API 수집 %d건)",
                warehouse.count("raw.users"), warehouse.count("raw.items"), warehouse.count("raw.events"), apiEvents);
    }

    private static boolean hasFiles(Path dir, String suffix) throws IOException {
        if (!Files.isDirectory(dir)) return false;
        try (Stream<Path> s = Files.list(dir)) {
            return s.anyMatch(p -> p.toString().endsWith(suffix) && p.toFile().length() > 0);
        }
    }
}

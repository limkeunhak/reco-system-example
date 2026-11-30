package com.example.recsys.api.service;

import com.example.recsys.api.config.RecsysProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 4단계 리뷰 #13: 배치는 파일 한 번에 append, 줄 단위 JSON 유지 */
class FileEventSinkTest {
    @Test
    void writeAllAppendsAllLinesInOneGo(@TempDir Path dir) throws Exception {
        var props = new RecsysProperties(null, null, null, 50, null, Map.of(), new RecsysProperties.Events(dir.toString()),
                null, null, null, null);
        var sink = new FileEventSink(props, new ObjectMapper());
        sink.writeAll(List.of(Map.of("event_id", "a1"), Map.of("event_id", "a2"), Map.of("event_id", "a3")));
        sink.write(Map.of("event_id", "a4"));
        try (var files = Files.list(dir)) {
            List<String> lines = Files.readAllLines(files.findFirst().orElseThrow());
            assertThat(lines).containsExactly("{\"event_id\":\"a1\"}", "{\"event_id\":\"a2\"}", "{\"event_id\":\"a3\"}", "{\"event_id\":\"a4\"}");
        }
    }
}

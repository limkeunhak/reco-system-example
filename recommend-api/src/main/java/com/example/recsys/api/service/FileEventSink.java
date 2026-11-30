package com.example.recsys.api.service;

import com.example.recsys.api.config.RecsysProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.Map;

/**
 * 이벤트를 일자별 JSON Lines 파일에 한 줄씩 추가한다: data/raw/api-events/events-2026-11-30.jsonl
 * pipeline 의 ingest 단계가 이 디렉터리를 읽어 raw.events 에 합친다 (피드백 루프).
 *
 * <p>한계: 서버가 여러 대면 파일도 여러 개, 디스크가 가득 차면 유실, 동기 쓰기라 느리다.
 * 그래서 실무는 Kafka 같은 메시지 큐로 보내고 별도 컨슈머가 S3/Snowflake 에 적재한다.
 */
@Component
public class FileEventSink implements EventSink {

    private final Path dir;
    private final ObjectMapper mapper;

    public FileEventSink(RecsysProperties props, ObjectMapper mapper) {
        this.dir = Path.of(props.events().dir());
        this.mapper = mapper;
    }

    @Override
    public void write(Map<String, Object> event) {
        writeAll(java.util.List.of(event));
    }

    /** 배치 전체를 파일 한 번 열고 한 번에 append (4단계 리뷰 #13: 예전엔 건마다 open/close) */
    @Override
    public synchronized void writeAll(java.util.List<Map<String, Object>> events) {
        if (events.isEmpty()) return;
        try {
            Files.createDirectories(dir);
            StringBuilder sb = new StringBuilder();
            for (Map<String, Object> e : events) sb.append(mapper.writeValueAsString(e)).append('\n');
            Path file = dir.resolve("events-" + LocalDate.now() + ".jsonl");
            Files.writeString(file, sb, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

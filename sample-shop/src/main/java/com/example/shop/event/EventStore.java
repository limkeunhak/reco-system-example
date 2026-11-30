package com.example.shop.event;

import com.example.shop.config.ShopProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * sample-shop 쪽 이벤트 기록 (A/B 결과 화면용). 메모리 + 로컬 JSONL 파일.
 * 재시작해도 A/B 표가 유지되도록 시작할 때 파일을 다시 읽는다.
 * (recommend-api 로 보낸 이벤트는 저쪽 data/raw/api-events 에 쌓여 다음 파이프라인 학습 입력이 된다)
 */
@Component
public class EventStore {

    private static final Logger log = LoggerFactory.getLogger(EventStore.class);

    private final List<ShopEvent> events = new ArrayList<>();
    private final ObjectMapper mapper;
    private final Path file;
    private BufferedWriter writer;

    public EventStore(ShopProperties props, ObjectMapper mapper) {
        this.mapper = mapper;
        String f = props.events().localLog();
        this.file = (f == null || f.isBlank()) ? null : Path.of(f);
        if (file != null) {
            loadExisting();
            openWriter();
        }
    }

    private void loadExisting() {
        if (!Files.exists(file)) return;
        try {
            int bad = 0;
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    events.add(mapper.readValue(line, ShopEvent.class));
                } catch (IOException e) {
                    bad++;
                }
            }
            log.info("로컬 이벤트 {}건 로드 ({}), 손상된 줄 {}", events.size(), file.toAbsolutePath(), bad);
        } catch (IOException e) {
            log.warn("로컬 이벤트 파일을 읽지 못했습니다: {}", e.toString());
        }
    }

    private void openWriter() {
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("로컬 이벤트 파일을 열 수 없어 메모리에만 기록합니다: {}", e.toString());
            writer = null;
        }
    }

    public synchronized void append(ShopEvent e) {
        events.add(e);
        if (writer == null) return;
        try {
            writer.write(mapper.writeValueAsString(e));
            writer.newLine();
            writer.flush();
        } catch (IOException ex) {
            log.warn("로컬 이벤트 기록 실패: {}", ex.toString());
        }
    }

    public synchronized List<ShopEvent> snapshot() {
        return List.copyOf(events);
    }

    public synchronized int size() {
        return events.size();
    }

    public synchronized void clear() {
        events.clear();
        if (file == null) return;
        try {
            if (writer != null) writer.close();
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("로컬 이벤트 파일 삭제 실패: {}", e.toString());
        }
        openWriter();
    }

    @PreDestroy
    public synchronized void close() throws IOException {
        if (writer != null) writer.close();
    }
}

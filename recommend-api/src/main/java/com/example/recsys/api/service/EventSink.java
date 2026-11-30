package com.example.recsys.api.service;

import java.util.Map;

/** 수집 이벤트 저장소 추상화. 로컬은 파일(JSONL), 실무는 Kafka/Kinesis 프로듀서로 바꿔 끼운다. */
public interface EventSink {
    void write(Map<String, Object> event);

    /** 여러 건을 한 번에 (배치 API). 기본 구현은 한 건씩, 파일 구현은 한 번에 append */
    default void writeAll(java.util.List<Map<String, Object>> events) {
        events.forEach(this::write);
    }
}

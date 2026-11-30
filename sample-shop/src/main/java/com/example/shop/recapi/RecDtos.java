package com.example.shop.recapi;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.List;

/**
 * recommend-api 응답 계약의 "게임 서버 쪽 사본".
 * recommend-api 의 web/dto/RecommendationResponse, SimilarItemsResponse, domain/RecommendedItem, experiment/Assignment 를 읽고 맞췄다.
 * 코드를 공유하지 않고 사본을 두는 이유: 서비스 간에는 JSON 계약만 공유해야 배포가 독립적이다.
 * ignoreUnknown = true → 상대가 필드를 추가해도(2단계) 이쪽은 깨지지 않는다 (tolerant reader).
 */
public final class RecDtos {
    private RecDtos() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecommendationResponse(String requestId, Long userId, String slot, String modelVersion,
                                         Experiment experiment, boolean fallback, String fallbackReason,
                                         List<RecItem> items, Instant servedAt,
                                         // ── recommend-api 2단계에서 추가된 필드 (없으면 null) ──
                                         Rerank rerank, List<Long> matchedCampaigns, String configVersion) {
        public List<RecItem> itemsOrEmpty() {
            return items == null ? List.of() : items;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SimilarItemsResponse(String requestId, Long itemId, String modelVersion, boolean fallback,
                                       String fallbackReason, List<RecItem> items, Instant servedAt) {
        public List<RecItem> itemsOrEmpty() {
            return items == null ? List.of() : items;
        }
    }

    /** model-server 실시간 재랭킹 결과. applied=false 면 reason (DISABLED, CONTROL_GROUP, TIMEOUT, UNAVAILABLE, CIRCUIT_OPEN ...) */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Rerank(boolean applied, String reason, String modelServerVersion, Integer recentItems) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Experiment(String experiment, String group, String algorithm, Integer bucket) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecItem(long itemId, String name, String category, int price, double score, String source) {}
}

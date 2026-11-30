package com.example.recsys.api.web.dto;

import com.example.recsys.api.domain.RecommendedItem;

import java.time.Instant;
import java.util.List;

public record SimilarItemsResponse(
        String requestId,
        long itemId,
        String modelVersion,
        boolean fallback,
        String fallbackReason,
        List<RecommendedItem> items,
        Instant servedAt) {}

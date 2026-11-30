package com.example.recsys.api.web.dto;

import com.example.recsys.api.domain.RecommendedItem;
import com.example.recsys.api.experiment.Assignment;

import java.time.Instant;
import java.util.List;

/**
 * 추천 응답. 게임 클라이언트는 items 만 쓰지만, requestId/modelVersion/experiment 는
 * 클라이언트가 노출·클릭 이벤트를 보낼 때 그대로 되돌려 보내야 한다 → "어떤 모델/그룹의 추천이 클릭됐나" 를 추적할 수 있다.
 */
public record RecommendationResponse(
        String requestId,
        long userId,
        String slot,
        String modelVersion,
        Assignment experiment,
        boolean fallback,
        String fallbackReason,
        List<RecommendedItem> items,
        Rerank rerank,
        List<Long> matchedCampaigns,
        String configVersion,
        Instant servedAt) {

    /**
     * 실시간 재랭킹(model-server) 결과. applied=false 면 reason 에 이유:
     * DISABLED(슬롯 설정 꺼짐) / CONTROL_GROUP(실험 대조군은 재랭킹 안 함) / NO_CANDIDATES /
     * TIMEOUT / UNAVAILABLE(서버 다운) / CIRCUIT_OPEN / ERROR / INVALID_RESPONSE / NO_MODEL(모델 서버에 모델 파일 없음)
     * versionMismatch=true: 재랭킹은 됐지만 model-server 가 요청 버전 대신 다른 버전 벡터를 썼다
     */
    public record Rerank(boolean applied, String reason, String modelServerVersion, int recentItems, boolean versionMismatch) {}
}

package com.example.recsys.api.web.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

/**
 * 클라이언트가 보내는 노출/클릭/구매 이벤트.
 * requestId, modelVersion, experimentGroup 은 추천 응답에서 받은 값을 그대로 넣는다 (귀속 = attribution).
 *
 * @param position 화면에서 몇 번째 카드였나 (1부터). 위치 편향 분석/보정(IPS)에 필요하다 — 위에 있을수록 많이 눌린다
 * @param source   이 카드를 고른 로직 (응답 items[].source: item_cf / popularity / campaign_pin / similar ...).
 *                 "캠페인 고정 노출 덕분에 생긴 클릭" 을 알고리즘 성과와 구분하려면 필요하다
 * @param ts       이벤트 발생 시각 (클라이언트 기준, 생략하면 서버 수신 시각). 서버 시각보다 5분 넘게 미래면 거부 — EventService 참고
 */
public record EventRequest(
        @NotNull @Positive Long userId,
        @NotNull @Positive Long itemId,
        @NotNull @Pattern(regexp = "(?i)impression|click|purchase", message = "impression, click, purchase 중 하나") String eventType,
        @Size(max = 32) String slot,
        @Size(max = 64) String requestId,
        @Size(max = 40) String modelVersion,
        @Size(max = 32) String experimentGroup,
        LocalDateTime ts,
        @Min(1) @Max(1000) Integer position,
        @Size(max = 32) String source) {}

package com.example.shop.event;

import java.time.LocalDateTime;

/**
 * sample-shop 이 기록하는 이벤트 한 건.
 * recommend-api EventRequest 에 있는 필드(userId, itemId, eventType, slot, requestId, modelVersion, experimentGroup, ts) +
 * 게임 서버 쪽 분석용 필드(position, source, bffFallback, simulated).
 *
 * @param position    화면에서 몇 번째 카드였나 (1부터). 위치 편향(위에 있을수록 많이 눌림)을 보정하려면 꼭 필요하다
 * @param source      이 카드를 고른 로직 (item_cf / popularity / similar / bff_default ...)
 * @param bffFallback 게임 서버 기본 진열(2차 fallback)로 보여준 카드인가
 */
public record ShopEvent(String eventId, LocalDateTime ts, long userId, long itemId, String eventType, String slot,
                        String requestId, Integer position, String modelVersion, String experimentGroup,
                        String source, boolean bffFallback, boolean simulated) {}

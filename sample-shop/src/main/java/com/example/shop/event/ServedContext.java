package com.example.shop.event;

import java.util.Map;

/**
 * 게임 서버가 "이 requestId 로 이 유저에게 무엇을 보여줬나" 를 기억해 둔 것.
 * 클라이언트는 requestId·itemId·position 만 보내고, 실험군/모델 버전은 서버가 여기서 채운다
 * → 클라이언트가 값을 조작하거나 빠뜨려도 귀속(attribution)이 틀어지지 않는다.
 */
public record ServedContext(String requestId, long userId, String slot, String modelVersion, String experimentGroup,
                            boolean bffFallback, Map<Long, Card> cards) {

    public record Card(int position, String source) {}
}

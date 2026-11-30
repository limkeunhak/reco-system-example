package com.example.shop.shop;

import java.util.List;
import java.util.Map;

/** 게임 서버 → 클라이언트 화면용 응답. 추천 서버 응답을 그대로 넘기지 않고 화면에 필요한 모양으로 다시 만든다. */
public final class ShopViews {
    private ShopViews() {}

    /** 상점 카드 한 장. position 은 화면에 실제로 보이는 순서(1부터) — 게임 서버가 보유 상품을 거른 "뒤" 의 위치다. */
    public record Card(long itemId, String name, String category, int price, boolean oneTime, int position,
                       String source, Double score) {}

    /**
     * 디버그 패널에 보여줄 추천 메타 정보.
     *
     * @param recFallback       추천 서버 "내부" fallback (1차: cold start, 서킷 OPEN 등으로 인기도 사용) — 추천 서버가 응답은 했다
     * @param bffFallback       게임 서버 기본 진열 (2차: 추천 서버가 응답하지 못함 / 빈 목록) — 추천 서버 응답을 쓰지 못했다
     * @param callOutcome       recommend-api 호출 결과 (OK / TIMEOUT / CONNECTION_REFUSED / HTTP_5XX ...)
     * @param paddedFromDefault 추천이 부족해서 기본 진열로 채운 카드 수
     * @param filteredOwned     게임 서버가 "이미 보유" 로 걸러낸 1회성 상품 수
     * @param rerankApplied     model-server 실시간 재랭킹이 적용됐나 (null = 추천 서버가 알려주지 않음)
     * @param rerankReason      적용 안 된 이유 (CONTROL_GROUP, TIMEOUT, CIRCUIT_OPEN ...)
     * @param matchedCampaigns  이 응답에 적용된 운영 캠페인 id
     * @param configVersion     추천 서버가 쓴 운영 설정 버전 (admin-console 변경이 반영됐는지 확인용)
     */
    public record RecMeta(String requestId, String modelVersion, String experiment, String experimentGroup,
                          String algorithm, boolean recFallback, String recFallbackReason,
                          boolean bffFallback, String bffFallbackReason, String message,
                          String callOutcome, String callError, long latencyMs,
                          int paddedFromDefault, int filteredOwned,
                          Boolean rerankApplied, String rerankReason, String modelServerVersion,
                          List<Long> matchedCampaigns, String configVersion) {}

    public record UserSummary(long userId, String nickname, int level, String payTier, String description,
                              long gold, int ownedCount) {}

    public record ShopView(UserSummary user, String slot, List<Card> cards, RecMeta meta) {}

    public record ItemDetail(long itemId, String name, String category, int price, boolean oneTime, boolean onSale,
                             boolean owned, int ownedCount) {}

    public record ItemView(UserSummary user, ItemDetail item, String similarSlot, List<Card> similar, RecMeta meta) {}

    public record PurchaseResult(boolean success, long itemId, String itemName, int price, long goldAfter,
                                 Map<Long, Integer> inventory, String eventId) {}
}

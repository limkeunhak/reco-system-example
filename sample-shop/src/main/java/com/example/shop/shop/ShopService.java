package com.example.shop.shop;

import com.example.shop.catalog.Catalog;
import com.example.shop.catalog.Item;
import com.example.shop.config.ShopProperties;
import com.example.shop.event.EventTracker;
import com.example.shop.event.ServedContext;
import com.example.shop.event.ShopEvent;
import com.example.shop.recapi.RecCall;
import com.example.shop.recapi.RecDtos.Experiment;
import com.example.shop.recapi.RecDtos.RecItem;
import com.example.shop.recapi.RecDtos.RecommendationResponse;
import com.example.shop.recapi.RecDtos.SimilarItemsResponse;
import com.example.shop.recapi.RecommendApiClient;
import com.example.shop.shop.ShopViews.Card;
import com.example.shop.shop.ShopViews.ItemDetail;
import com.example.shop.shop.ShopViews.ItemView;
import com.example.shop.shop.ShopViews.PurchaseResult;
import com.example.shop.shop.ShopViews.RecMeta;
import com.example.shop.shop.ShopViews.ShopView;
import com.example.shop.shop.ShopViews.UserSummary;
import com.example.shop.user.GameUser;
import com.example.shop.web.ShopException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 게임 서버(BFF)의 상점 로직.
 *
 * 왜 클라이언트가 recommend-api 를 직접 부르지 않고 게임 서버를 거치나:
 *  1) 인증: 클라이언트가 userId 를 마음대로 넣어 남의 추천을 볼 수 없게, 게임 서버가 인증된 userId 로만 부른다.
 *     추천 서버는 사내망에만 두고 외부에 노출하지 않는다.
 *  2) 유저 상태 결합: 재화·보유 상품·판매 상태 등 "게임 서버만 정확히 아는 정보" 로 추천 결과를 최종 보정한다
 *     (예: 방금 산 1회성 상품 제거). 추천 서버의 보유 정보는 이벤트 반영 지연이 있을 수 있다.
 *  3) 장애 격리: 추천 서버가 느리거나 죽어도 짧은 타임아웃 후 기본 진열로 화면을 그린다 (2차 fallback).
 *     클라이언트가 직접 부르면 앱마다 타임아웃/재시도 로직이 제각각이고, 앱 업데이트 없이는 고칠 수도 없다.
 *  4) 계약 변경 흡수: 추천 API 응답 모양이 바뀌어도 게임 서버만 고치면 되고, 클라이언트 배포가 필요 없다.
 */
@Service
public class ShopService {

    /** 보유 상품을 걸러도 화면을 채울 수 있게 조금 더 많이 받는다 */
    private static final int OVERFETCH = 5;
    public static final String SIMILAR_SLOT = "item_detail";
    /** recommend-api 가 운영 콘솔에서 꺼진 슬롯에 주는 fallbackReason */
    static final String SLOT_DISABLED = "SLOT_DISABLED";
    public static final String NO_RESPONSE_MESSAGE = "추천 서버 응답 없음 — 게임 서버 기본 진열을 보여줍니다";

    private final RecommendApiClient client;
    private final Catalog catalog;
    private final DefaultDisplay defaults;
    private final EventTracker tracker;
    private final int displaySize;

    public ShopService(RecommendApiClient client, Catalog catalog, DefaultDisplay defaults, EventTracker tracker,
                       ShopProperties props) {
        this.client = client;
        this.catalog = catalog;
        this.defaults = defaults;
        this.tracker = tracker;
        this.displaySize = props.displaySize();
    }

    public ShopView shop(GameUser user, String slot) {
        if (!defaults.knows(slot)) throw ShopException.badRequest("UNKNOWN_SLOT", "알 수 없는 slot: " + slot + " (가능: " + defaults.slots() + ")");
        RecCall<RecommendationResponse> call = client.recommendations(user.userId(), slot, displaySize + OVERFETCH);
        RecommendationResponse body = call.body();
        List<RecItem> recItems = call.ok() ? body.itemsOrEmpty() : List.of();
        // 운영 콘솔에서 꺼 둔 슬롯: 빈 목록은 "장애" 가 아니라 "영역을 숨겨라" 는 운영 의도다 (4단계 리뷰 #6).
        // 기본 진열로 채우면 운영자가 끈 영역이 다시 나타난다 → 빈 영역으로 둔다.
        boolean slotDisabled = call.ok() && SLOT_DISABLED.equals(body.fallbackReason());

        Assembled a = slotDisabled ? new Assembled(List.of(), 0, 0) : assemble(recItems, user, slot, null, displaySize);
        Experiment exp = body != null ? body.experiment() : null;
        String bffReason = slotDisabled ? null : !call.ok() ? call.outcome().name() : recItems.isEmpty() ? "EMPTY_RESPONSE" : null;
        RecMeta meta = new RecMeta(
                call.ok() && body.requestId() != null ? body.requestId() : call.requestId(),
                body != null ? body.modelVersion() : null,
                exp != null ? exp.experiment() : null,
                exp != null ? exp.group() : null,
                exp != null ? exp.algorithm() : null,
                body != null && body.fallback(), body != null ? body.fallbackReason() : null,
                bffReason != null, bffReason,
                slotDisabled ? "운영 설정으로 꺼진 영역입니다 (SLOT_DISABLED) — 화면에서 숨깁니다"
                        : bffReason == null ? null : !call.ok() ? NO_RESPONSE_MESSAGE : "추천 서버가 빈 목록을 반환 — 게임 서버 기본 진열을 보여줍니다",
                call.outcome().name(), call.error(), call.latencyMs(), a.padded, a.filteredOwned,
                body != null && body.rerank() != null ? body.rerank().applied() : null,
                body != null && body.rerank() != null ? body.rerank().reason() : null,
                body != null && body.rerank() != null ? body.rerank().modelServerVersion() : null,
                body != null && body.matchedCampaigns() != null ? body.matchedCampaigns() : List.of(),
                body != null ? body.configVersion() : null);
        remember(user, slot, meta, a.cards);
        return new ShopView(summary(user), slot, a.cards, meta);
    }

    public ItemView item(GameUser user, long itemId) {
        Item item = catalog.find(itemId).orElseThrow(() -> ShopException.notFound("UNKNOWN_ITEM", "없는 상품: " + itemId));
        RecCall<SimilarItemsResponse> call = client.similar(itemId, 6 + OVERFETCH);
        SimilarItemsResponse body = call.body();
        List<RecItem> recItems = call.ok() ? body.itemsOrEmpty() : List.of();
        Assembled a = assemble(recItems, user, null, item, 6);
        String bffReason = !call.ok() ? call.outcome().name() : recItems.isEmpty() ? "EMPTY_RESPONSE" : null;
        RecMeta meta = new RecMeta(
                call.ok() && body.requestId() != null ? body.requestId() : call.requestId(),
                body != null ? body.modelVersion() : null, null, null, "similar",
                body != null && body.fallback(), body != null ? body.fallbackReason() : null,
                bffReason != null, bffReason,
                bffReason == null ? null : "연관 상품 응답 없음 — 같은 카테고리 상품을 보여줍니다",
                call.outcome().name(), call.error(), call.latencyMs(), a.padded, a.filteredOwned,
                null, null, null, List.of(), null);
        remember(user, SIMILAR_SLOT, meta, a.cards);
        int count = user.inventory().getOrDefault(itemId, 0);
        ItemDetail detail = new ItemDetail(item.itemId(), item.name(), item.category(), item.price(), item.oneTime(),
                item.onSale(), count > 0, count);
        return new ItemView(summary(user), detail, SIMILAR_SLOT, a.cards, meta);
    }

    /**
     * 구매: 재화 차감 + 보유 추가 (게임 서버의 진실) → purchase 이벤트 기록·전달.
     * requestId/position 은 "어느 추천 카드를 통해 샀나" 귀속용. 상점 밖(직접 검색 등)에서 사면 비워 둔다.
     */
    public PurchaseResult purchase(GameUser user, long itemId, String requestId, String slot, Integer position, boolean simulated) {
        Item item = catalog.find(itemId).orElseThrow(() -> ShopException.notFound("UNKNOWN_ITEM", "없는 상품: " + itemId));
        if (!item.onSale()) throw ShopException.conflict("NOT_ON_SALE", "판매가 끝난 상품입니다");
        String fail = user.buy(itemId, item.price(), item.oneTime());
        if ("ALREADY_OWNED".equals(fail)) throw ShopException.conflict(fail, "이미 보유한 1회성 상품입니다");
        if ("INSUFFICIENT_GOLD".equals(fail)) throw ShopException.conflict(fail, "골드가 부족합니다");
        ShopEvent e = tracker.track(user.userId(), new EventTracker.Input("purchase", itemId, requestId, slot, position), simulated);
        return new PurchaseResult(true, itemId, item.name(), item.price(), user.gold(), user.inventory(), e == null ? null : e.eventId());
    }

    public UserSummary summary(GameUser u) {
        return new UserSummary(u.userId(), u.nickname(), u.level(), u.payTier(), u.description(), u.gold(), u.inventory().size());
    }

    private record Assembled(List<Card> cards, int padded, int filteredOwned) {}

    /**
     * 추천 결과 → 화면 카드. ① 게임 서버 상품 마스터로 다시 확인(판매 중/보유) ② 부족하면 기본 진열로 채움 ③ position 부여.
     * similarBase 가 있으면 연관 상품 모드 (채움 = 같은 카테고리).
     */
    private Assembled assemble(List<RecItem> recItems, GameUser user, String slot, Item similarBase, int size) {
        List<Card> cards = new ArrayList<>();
        Set<Long> used = new HashSet<>();
        if (similarBase != null) used.add(similarBase.itemId());
        int filteredOwned = 0;
        for (RecItem r : recItems) {
            if (cards.size() >= size) break;
            Item it = catalog.find(r.itemId()).orElse(null);
            if (it == null || !it.onSale() || used.contains(it.itemId())) continue; // 게임 서버가 모르는/판매 종료 상품은 노출하지 않음
            if (it.oneTime() && user.owns(it.itemId())) {
                filteredOwned++;
                continue;
            }
            used.add(it.itemId());
            cards.add(card(it, cards.size() + 1, r.source(), r.score()));
        }
        int padded = 0;
        if (cards.size() < size) {
            List<Item> fill = similarBase != null
                    ? defaults.sameCategory(similarBase, user, size + used.size())
                    : defaults.pick(slot, user, used, size - cards.size());
            for (Item it : fill) {
                if (cards.size() >= size) break;
                if (!used.add(it.itemId())) continue;
                cards.add(card(it, cards.size() + 1, DefaultDisplay.SOURCE, null));
                padded++;
            }
        }
        return new Assembled(cards, padded, filteredOwned);
    }

    private static Card card(Item it, int position, String source, Double score) {
        return new Card(it.itemId(), it.name(), it.category(), it.price(), it.oneTime(), position, source, score);
    }

    /**
     * "이 requestId 로 무엇을 보여줬나" 를 기억한다 (이후 노출·클릭 귀속용).
     * 2차 fallback(게임 서버 기본 진열)이면 실험군·모델 버전을 기록하지 않는다 (4단계 리뷰 #6):
     * 추천 서버가 보여준 게 아니므로 control/treatment CTR 에 섞이면 장애가 알고리즘 성능 하락처럼 보인다. A/B 에서는 (none) 으로 집계된다.
     */
    private void remember(GameUser user, String slot, RecMeta meta, List<Card> cards) {
        Map<Long, ServedContext.Card> m = new LinkedHashMap<>();
        cards.forEach(c -> m.put(c.itemId(), new ServedContext.Card(c.position(), c.source())));
        boolean bff = meta.bffFallback();
        tracker.rememberServed(new ServedContext(meta.requestId(), user.userId(), slot, bff ? null : meta.modelVersion(),
                bff ? null : meta.experimentGroup(), bff, m));
    }
}

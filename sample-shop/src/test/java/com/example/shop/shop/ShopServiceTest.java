package com.example.shop.shop;

import com.example.shop.TestSupport;
import com.example.shop.catalog.Catalog;
import com.example.shop.config.ShopProperties;
import com.example.shop.event.EventForwarder;
import com.example.shop.event.EventStore;
import com.example.shop.event.EventTracker;
import com.example.shop.event.ShopEvent;
import com.example.shop.recapi.RecommendApiClient;
import com.example.shop.shop.ShopViews.Card;
import com.example.shop.shop.ShopViews.ShopView;
import com.example.shop.user.GameUser;
import com.example.shop.web.ShopException;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 추천 서버 상태별로 "화면용 응답(ShopView)" 이 어떻게 나오는지 */
class ShopServiceTest {

    MockWebServer server;
    EventStore store;
    EventTracker tracker;
    final GameUser user = new GameUser(1, "t", 10, "LOW", "", 1_000_000, false);

    ShopService serviceFor(String baseUrl) {
        ShopProperties props = TestSupport.props(baseUrl, false);
        Catalog catalog = TestSupport.catalog();
        RecommendApiClient client = new RecommendApiClient(props);
        store = new EventStore(props, TestSupport.mapper());
        tracker = new EventTracker(store, new EventForwarder(client, props));
        return new ShopService(client, catalog, new DefaultDisplay(catalog, props), tracker, props);
    }

    ShopService withStub(MockResponse... responses) throws Exception {
        server = new MockWebServer();
        for (MockResponse r : responses) server.enqueue(r);
        server.start();
        return serviceFor(server.url("/").toString().replaceAll("/$", ""));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) server.shutdown();
    }

    static MockResponse json(int code, String body) {
        return new MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body);
    }

    static final long[] TEN = {6, 9, 21, 44, 2, 4, 7, 15, 18, 23, 30, 31};

    @Test
    void 정상_응답이면_추천_순서대로_카드와_실험_메타가_나온다() throws Exception {
        ShopService s = withStub(json(200, TestSupport.recJson("rid-ok", "treatment", "item_cf", false, null, TEN)));

        ShopView v = s.shop(user, "shop_main");

        assertThat(v.cards()).hasSize(10);
        assertThat(v.cards()).extracting(Card::itemId).startsWith(6L, 9L, 21L);
        assertThat(v.cards()).extracting(Card::position).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        assertThat(v.cards()).allMatch(c -> c.source().equals("item_cf"));
        // 이름/가격은 추천 응답이 아니라 게임 서버 상품 마스터 기준
        assertThat(v.cards().get(0).name()).isEqualTo(TestSupport.catalog().find(6).orElseThrow().name());
        assertThat(v.meta().bffFallback()).isFalse();
        assertThat(v.meta().requestId()).isEqualTo("rid-ok");
        assertThat(v.meta().experimentGroup()).isEqualTo("treatment");
        assertThat(v.meta().modelVersion()).isEqualTo("v20261130");
        assertThat(v.meta().callOutcome()).isEqualTo("OK");
    }

    /** 3단계: recommend-api 2단계 응답 필드(rerank, matchedCampaigns, configVersion, campaign_pin) 를 디버그 메타로 전달 */
    @Test
    void 재랭킹_캠페인_설정버전_필드와_PIN_카드_source_를_그대로_전달한다() throws Exception {
        String body = TestSupport.recJson("rid-p2", "treatment", "item_cf", false, null, TEN)
                .replaceFirst("\"source\":\"item_cf\"", "\"source\":\"campaign_pin\"")
                .replace("\"newTopLevelField\"", "\"rerank\":{\"applied\":false,\"reason\":\"CIRCUIT_OPEN\",\"recentItems\":2},"
                        + "\"matchedCampaigns\":[7],\"configVersion\":\"cfg-1\",\"newTopLevelField\"");
        ShopView v = withStub(json(200, body)).shop(user, "shop_main");
        assertThat(v.cards().get(0).source()).isEqualTo("campaign_pin");
        assertThat(v.meta().rerankApplied()).isFalse();
        assertThat(v.meta().rerankReason()).isEqualTo("CIRCUIT_OPEN");
        assertThat(v.meta().matchedCampaigns()).containsExactly(7L);
        assertThat(v.meta().configVersion()).isEqualTo("cfg-1");
        // 1단계 응답(필드 없음)에서는 null / 빈 목록
        ShopView old = withStub(json(200, TestSupport.recJson("rid-old", "treatment", "item_cf", false, null, TEN))).shop(user, "shop_main");
        assertThat(old.meta().rerankApplied()).isNull();
        assertThat(old.meta().matchedCampaigns()).isEmpty();
    }

    /** 4단계 리뷰 #6: SLOT_DISABLED 는 운영 의도(영역 숨김) → 기본 진열로 채우지 않는다 */
    @Test
    void 운영_콘솔에서_꺼진_슬롯은_기본_진열로_채우지_않고_빈_영역() throws Exception {
        ShopView v = withStub(json(200, TestSupport.recJson("rid-off", "treatment", "item_cf", true, "SLOT_DISABLED"))).shop(user, "shop_main");
        assertThat(v.cards()).isEmpty();
        assertThat(v.meta().bffFallback()).isFalse();
        assertThat(v.meta().recFallbackReason()).isEqualTo("SLOT_DISABLED");
        assertThat(v.meta().message()).contains("꺼진 영역");
    }

    /** 4단계 리뷰 #6: 2차 fallback(기본 진열)에서 생긴 노출은 실험군으로 귀속되지 않는다 */
    @Test
    void 기본_진열로_보여준_카드의_이벤트는_실험군_없이_기록된다() throws Exception {
        ShopService s = withStub(json(200, TestSupport.recJson("rid-empty", "treatment", "item_cf", false, null)));  // 빈 목록 → 2차 fallback
        ShopView v = s.shop(user, "shop_main");
        assertThat(v.meta().bffFallback()).isTrue();
        var e = tracker.track(user.userId(), new com.example.shop.event.EventTracker.Input("impression", v.cards().get(0).itemId(),
                v.meta().requestId(), "shop_main", 1), false);
        assertThat(e.experimentGroup()).isNull();
        assertThat(e.modelVersion()).isNull();
        assertThat(e.bffFallback()).isTrue();
    }

    @Test
    void 추천_서버_내부_fallback_은_그대로_표시하고_2차_fallback_은_아니다() throws Exception {
        ShopService s = withStub(json(200, TestSupport.recJson("rid", "treatment", "popularity", true, "NO_CANDIDATES", TEN)));
        ShopView v = s.shop(user, "shop_main");
        assertThat(v.meta().recFallback()).isTrue();
        assertThat(v.meta().recFallbackReason()).isEqualTo("NO_CANDIDATES");
        assertThat(v.meta().bffFallback()).isFalse();
    }

    @Test
    void 타임아웃이면_게임서버_기본_진열과_응답없음_메시지() throws Exception {
        ShopService s = withStub(json(200, TestSupport.recJson("rid", "control", "popularity", false, null, TEN))
                .setHeadersDelay(1500, TimeUnit.MILLISECONDS));
        assertDefaultDisplay(s.shop(user, "shop_main"), "TIMEOUT");
    }

    @Test
    void _5xx_이면_게임서버_기본_진열() throws Exception {
        ShopService s = withStub(json(500, "{\"code\":\"INTERNAL_ERROR\"}"));
        assertDefaultDisplay(s.shop(user, "shop_main"), "HTTP_5XX");
    }

    @Test
    void 연결_거부면_게임서버_기본_진열() throws Exception {
        ShopService s = serviceFor("http://127.0.0.1:" + TestSupport.closedPort());
        assertDefaultDisplay(s.shop(user, "shop_main"), "CONNECTION_REFUSED");
    }

    private void assertDefaultDisplay(ShopView v, String reason) {
        assertThat(v.meta().bffFallback()).isTrue();
        assertThat(v.meta().bffFallbackReason()).isEqualTo(reason);
        assertThat(v.meta().message()).contains("추천 서버 응답 없음");
        assertThat(v.meta().experimentGroup()).isNull(); // 실험군을 모른다 → A/B 표에서 (none)
        assertThat(v.meta().requestId()).startsWith("shop-"); // 그래도 게임 서버 requestId 로 이벤트를 묶는다
        assertThat(v.cards()).extracting(Card::itemId).containsExactlyElementsOf(TestSupport.MAIN_DEFAULT.subList(0, 10));
        assertThat(v.cards()).allMatch(c -> c.source().equals(DefaultDisplay.SOURCE));
    }

    @Test
    void 빈_목록이면_EMPTY_RESPONSE_로_기본_진열() throws Exception {
        ShopService s = withStub(json(200, TestSupport.recJson("rid", "treatment", "item_cf", true, "NO_ACTIVE_MODEL")));
        ShopView v = s.shop(user, "shop_main");
        assertThat(v.meta().bffFallback()).isTrue();
        assertThat(v.meta().bffFallbackReason()).isEqualTo("EMPTY_RESPONSE");
        assertThat(v.meta().recFallbackReason()).isEqualTo("NO_ACTIVE_MODEL");
        assertThat(v.cards()).hasSize(10);
    }

    @Test
    void 구매한_1회성_상품은_추천에_와도_빼고_기본_진열로_채운다() throws Exception {
        // 2(코스튬, 1회성) 를 산 뒤, 추천 서버가 아직 모르고 2 를 또 준 상황 (보유 반영 지연)
        ShopService s = withStub(json(200, TestSupport.recJson("rid", "treatment", "item_cf", false, null, 2, 6, 9)));
        s.purchase(user, 2, null, null, null, false);

        ShopView v = s.shop(user, "shop_main");

        assertThat(v.cards()).extracting(Card::itemId).doesNotContain(2L).startsWith(6L, 9L);
        assertThat(v.meta().filteredOwned()).isEqualTo(1);
        assertThat(v.meta().paddedFromDefault()).isEqualTo(8);
        assertThat(v.cards().subList(2, 10)).allMatch(c -> c.source().equals(DefaultDisplay.SOURCE));
        assertThat(v.cards()).extracting(Card::position).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
    }

    @Test
    void 구매는_재화를_차감하고_1회성_재구매와_잔액부족을_막는다() throws Exception {
        ShopService s = serviceFor("http://127.0.0.1:" + TestSupport.closedPort());
        GameUser poor = new GameUser(2, "p", 1, "NONE", "", 40_000, false);

        var r = s.purchase(poor, 2, "rid-x", "shop_main", 3, false); // 33,000 G 코스튬
        assertThat(r.goldAfter()).isEqualTo(7_000);
        assertThat(poor.owns(2)).isTrue();
        assertThatThrownBy(() -> s.purchase(poor, 2, null, null, null, false)).isInstanceOf(ShopException.class).hasMessageContaining("이미 보유");
        assertThatThrownBy(() -> s.purchase(poor, 4, null, null, null, false)).isInstanceOf(ShopException.class).hasMessageContaining("골드");

        List<ShopEvent> purchases = store.snapshot().stream().filter(e -> e.eventType().equals("purchase")).toList();
        assertThat(purchases).hasSize(1);
        assertThat(purchases.get(0).position()).isEqualTo(3);
    }

    @Test
    void 연관상품이_실패하면_같은_카테고리로_채운다() throws Exception {
        ShopService s = serviceFor("http://127.0.0.1:" + TestSupport.closedPort());
        var v = s.item(user, 2); // COSTUME
        assertThat(v.meta().bffFallback()).isTrue();
        assertThat(v.similar()).hasSize(6).allMatch(c -> c.category().equals("COSTUME") && c.itemId() != 2);
    }

    @Test
    void 모르는_slot_은_400() throws Exception {
        ShopService s = serviceFor("http://127.0.0.1:" + TestSupport.closedPort());
        assertThatThrownBy(() -> s.shop(user, "nope")).isInstanceOf(ShopException.class);
    }
}

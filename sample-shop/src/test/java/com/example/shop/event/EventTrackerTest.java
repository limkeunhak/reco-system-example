package com.example.shop.event;

import com.example.shop.TestSupport;
import com.example.shop.config.ShopProperties;
import com.example.shop.recapi.RecommendApiClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventTrackerTest {

    EventStore store;
    EventForwarder forwarder;
    EventTracker tracker;

    @BeforeEach
    void setUp() {
        ShopProperties props = TestSupport.props("http://127.0.0.1:1", true);
        store = new EventStore(props, TestSupport.mapper());
        forwarder = new EventForwarder(new RecommendApiClient(props), props);
        tracker = new EventTracker(store, forwarder);
        tracker.rememberServed(new ServedContext("rid-1", 7, "shop_main", "v1", "treatment", false,
                Map.of(100L, new ServedContext.Card(3, "item_cf"))));
    }

    @Test
    void 귀속정보는_서버가_기억한_응답에서_채운다() {
        // 클라이언트는 position 을 틀리게(99) 보내고 실험군은 안 보냈다
        ShopEvent e = tracker.track(7, new EventTracker.Input("impression", 100, "rid-1", "shop_main", 99), false);
        assertThat(e.experimentGroup()).isEqualTo("treatment");
        assertThat(e.modelVersion()).isEqualTo("v1");
        assertThat(e.position()).isEqualTo(3);
        assertThat(e.source()).isEqualTo("item_cf");
        assertThat(forwarder.queued()).isEqualTo(1); // 비동기 전달 큐에 들어감
    }

    @Test
    void 같은_응답의_같은_상품_노출과_클릭은_한번만_센다() {
        assertThat(tracker.track(7, new EventTracker.Input("impression", 100, "rid-1", "shop_main", 3), false)).isNotNull();
        assertThat(tracker.track(7, new EventTracker.Input("IMPRESSION", 100, "rid-1", "shop_main", 3), false)).isNull();
        assertThat(tracker.track(7, new EventTracker.Input("click", 100, "rid-1", "shop_main", 3), false)).isNotNull();
        assertThat(tracker.track(7, new EventTracker.Input("click", 100, "rid-1", "shop_main", 3), false)).isNull();
        // 다른 응답(새로 상점을 연 것)이면 다시 센다
        assertThat(tracker.track(7, new EventTracker.Input("impression", 100, "rid-2", "shop_main", 1), false)).isNotNull();
        assertThat(store.size()).isEqualTo(3);
    }

    @Test
    void 구매는_중복제거하지_않는다() {
        tracker.track(7, new EventTracker.Input("purchase", 100, "rid-1", "shop_main", 3), false);
        tracker.track(7, new EventTracker.Input("purchase", 100, "rid-1", "shop_main", 3), false);
        assertThat(store.size()).isEqualTo(2);
    }

    @Test
    void 남의_requestId_로는_귀속하지_않는다() {
        ShopEvent e = tracker.track(8, new EventTracker.Input("click", 100, "rid-1", "shop_main", 3), false);
        assertThat(e.experimentGroup()).isNull();
        assertThat(e.modelVersion()).isNull();
    }

    @Test
    void 잘못된_eventType_은_거절() {
        assertThatThrownBy(() -> tracker.track(7, new EventTracker.Input("view", 100, null, null, null), false))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

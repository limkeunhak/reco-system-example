package com.example.shop.sim;

import com.example.shop.TestSupport;
import com.example.shop.catalog.Catalog;
import com.example.shop.config.ShopProperties;
import com.example.shop.event.EventForwarder;
import com.example.shop.event.EventStore;
import com.example.shop.event.EventTracker;
import com.example.shop.event.ShopEvent;
import com.example.shop.recapi.RecommendApiClient;
import com.example.shop.shop.DefaultDisplay;
import com.example.shop.shop.ShopService;
import com.example.shop.user.UserService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TrafficSimulatorTest {

    @Test
    void 위치가_아래일수록_선호와_다를수록_클릭확률이_낮다() {
        assertThat(TrafficSimulator.clickProbability(1, true)).isGreaterThan(TrafficSimulator.clickProbability(1, false));
        assertThat(TrafficSimulator.clickProbability(1, false)).isGreaterThan(TrafficSimulator.clickProbability(10, false));
        assertThat(TrafficSimulator.clickProbability(1, true)).isLessThanOrEqualTo(1.0);
    }

    @Test
    void 선호_카테고리는_이력이_없으면_userId_로_결정적이고_서로_다르다() {
        PreferenceModel pm = new PreferenceModel(Map.of(5L, List.of("PET")));
        assertThat(pm.preferred(42)).hasSize(2).doesNotHaveDuplicates().isEqualTo(pm.preferred(42));
        assertThat(pm.preferred(5)).hasSize(2).startsWith("PET").doesNotHaveDuplicates();
    }

    @Test
    void 추천_서버가_없어도_시뮬레이션이_돌고_이벤트가_기록된다() throws Exception {
        ShopProperties props = TestSupport.props("http://127.0.0.1:" + TestSupport.closedPort(), false);
        Catalog catalog = TestSupport.catalog();
        RecommendApiClient client = new RecommendApiClient(props);
        EventStore store = new EventStore(props, TestSupport.mapper());
        EventTracker tracker = new EventTracker(store, new EventForwarder(client, props));
        ShopService shop = new ShopService(client, catalog, new DefaultDisplay(catalog, props), tracker, props);
        UserService users = new UserService();
        TrafficSimulator sim = new TrafficSimulator(shop, users, tracker, catalog, props);

        Map<String, Object> s = sim.runSync(20, 2, 0.2, 42L);

        assertThat(s.get("sessions")).isEqualTo(40L);
        assertThat(s.get("bffFallbackSessions")).isEqualTo(40L);
        assertThat(s.get("impressions")).isEqualTo(400L);
        List<ShopEvent> events = store.snapshot();
        assertThat(events).allMatch(ShopEvent::simulated);
        assertThat(events).filteredOn(e -> e.eventType().equals("impression")).allMatch(e -> e.position() != null && e.requestId() != null);
        assertThat(events.stream().filter(e -> e.eventType().equals("click")).count()).isEqualTo((long) s.get("clicks"));
    }

    /** 4단계 리뷰 #11: 과거 로그가 바뀌면(파이프라인 재생성) 선호 모델을 다시 읽는다 */
    @Test
    void 과거_로그가_바뀌면_선호_모델을_다시_읽는다(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path f = dir.resolve("events_2026-11-01.csv");
        java.nio.file.Files.writeString(f, "event_id,ts,user_id,item_id,event_type,slot,session_id\ng1,2026-11-01 00:00:00,1,1,click,shop_main,s\n");
        ShopProperties base = TestSupport.props("http://127.0.0.1:1", false);
        ShopProperties props = new ShopProperties(base.recommendApi(), base.catalog(), base.defaultDisplay(), base.displaySize(),
                base.events(), new ShopProperties.Simulator(dir.toString(), 2000));
        Catalog catalog = TestSupport.catalog();
        RecommendApiClient client = new RecommendApiClient(props);
        EventStore store = new EventStore(props, TestSupport.mapper());
        EventTracker tracker = new EventTracker(store, new EventForwarder(client, props));
        ShopService shop = new ShopService(client, catalog, new DefaultDisplay(catalog, props), tracker, props);
        TrafficSimulator sim = new TrafficSimulator(shop, new UserService(), tracker, catalog, props);

        PreferenceModel first = sim.prefs();
        assertThat(sim.prefs()).isSameAs(first);       // 그대로면 다시 읽지 않는다
        java.nio.file.Files.writeString(dir.resolve("events_2026-11-02.csv"), "event_id,ts,user_id,item_id,event_type,slot,session_id\n");
        assertThat(sim.prefs()).isNotSameAs(first);
    }

    /** 3단계: 신규 유저(학습 데이터에 없음) 비율. 이 유저들의 이벤트가 다음 배치에서 개인화로 이어지는지 확인하는 재료 */
    @Test
    void 신규_유저_비율만큼_학습_데이터에_없는_id_로_방문한다() throws Exception {
        ShopProperties props = TestSupport.props("http://127.0.0.1:" + TestSupport.closedPort(), false);
        Catalog catalog = TestSupport.catalog();
        RecommendApiClient client = new RecommendApiClient(props);
        EventStore store = new EventStore(props, TestSupport.mapper());
        EventTracker tracker = new EventTracker(store, new EventForwarder(client, props));
        ShopService shop = new ShopService(client, catalog, new DefaultDisplay(catalog, props), tracker, props);
        TrafficSimulator sim = new TrafficSimulator(shop, new UserService(), tracker, catalog, props);

        Map<String, Object> s = sim.runSync(10, 1, 0.0, 7L, 1.0);

        assertThat(s.get("newUsers")).isEqualTo(10L);
        assertThat(store.snapshot()).allMatch(e -> e.userId() >= TrafficSimulator.NEW_USER_BASE);
        assertThat(sim.runSync(10, 1, 0.0, 7L, 0.0).get("newUsers")).isEqualTo(0L);
    }
}

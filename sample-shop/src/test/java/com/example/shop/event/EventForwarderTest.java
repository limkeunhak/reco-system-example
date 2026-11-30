package com.example.shop.event;

import com.example.shop.TestSupport;
import com.example.shop.config.ShopProperties;
import com.example.shop.recapi.RecommendApiClient;
import com.fasterxml.jackson.databind.JsonNode;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class EventForwarderTest {

    MockWebServer server;
    EventForwarder forwarder;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        forwarder = new EventForwarder(new RecommendApiClient(TestSupport.props(server.url("/").toString().replaceAll("/$", ""))),
                TestSupport.props(server.url("/").toString()));
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    static ShopEvent ev(long itemId) {
        return new ShopEvent("e" + itemId, LocalDateTime.of(2026, 11, 30, 10, 0, 0, 123_000_000), 7, itemId, "impression",
                "shop_main", "rid-1", 2, "v1", "treatment", "item_cf", false, false);
    }

    @Test
    void 요청_본문은_EventRequest_필드에_맞춘다() throws Exception {
        Map<String, Object> m = EventForwarder.toRequest(ev(5), true);
        // position, source 는 recommend-api 3단계 EventRequest 필드 (웨어하우스 stg.events 까지 적재된다)
        assertThat(m).containsOnlyKeys("userId", "itemId", "eventType", "slot", "requestId", "modelVersion", "experimentGroup", "ts",
                "position", "source");
        assertThat(m.get("source")).isEqualTo("item_cf");
        assertThat(m.get("ts")).isEqualTo("2026-11-30T10:00");  // 초 단위로 자른 ISO-8601 (LocalDateTime)
        assertThat(EventForwarder.toRequest(ev(5), false)).doesNotContainKey("position");

        server.enqueue(new MockResponse().setResponseCode(202));
        forwarder.enqueue(ev(5));
        assertThat(forwarder.flushOnce()).isTrue();
        JsonNode body = TestSupport.mapper().readTree(server.takeRequest().getBody().readUtf8());
        assertThat(body.get("experimentGroup").asText()).isEqualTo("treatment");
        assertThat(body.get("requestId").asText()).isEqualTo("rid-1");
        assertThat(forwarder.stats().get("sent")).isEqualTo(1L);
    }

    @Test
    void 실패하면_다시_큐에_넣고_3번째_실패에_버린다() {
        for (int i = 0; i < 3; i++) server.enqueue(new MockResponse().setResponseCode(503));
        forwarder.enqueue(ev(5));

        assertThat(forwarder.flushOnce()).isFalse();
        assertThat(forwarder.queued()).isEqualTo(1);
        assertThat(forwarder.flushOnce()).isFalse();
        assertThat(forwarder.flushOnce()).isFalse();
        assertThat(forwarder.queued()).isZero();
        assertThat(forwarder.stats().get("dropped")).isEqualTo(1L);
        assertThat(forwarder.stats().get("failedAttempts")).isEqualTo(3L);
    }

    @Test
    void 실패하면_남은_배치는_시도하지_않고_보존한다() {
        server.enqueue(new MockResponse().setResponseCode(503));
        for (int i = 0; i < 5; i++) forwarder.enqueue(ev(i + 1));
        assertThat(forwarder.flushOnce()).isFalse();
        assertThat(server.getRequestCount()).isEqualTo(1); // 죽은 서버를 5번 두드리지 않는다
        assertThat(forwarder.queued()).isEqualTo(5);
    }

    @Test
    void _4xx_는_재시도하지_않고_버린다() {
        server.enqueue(new MockResponse().setResponseCode(400));
        forwarder.enqueue(ev(5));
        forwarder.flushOnce();
        assertThat(forwarder.queued()).isZero();
        assertThat(forwarder.stats().get("dropped")).isEqualTo(1L);
    }

    private EventForwarder batchForwarder() {
        String base = server.url("/").toString().replaceAll("/$", "");
        return new EventForwarder(new RecommendApiClient(TestSupport.batchProps(base)), TestSupport.batchProps(base));
    }

    /** 3단계: 배치 API 로 한 번에 보내고, 건별 거절은 그 건만 버린다 */
    @Test
    void 배치_API_로_묶어_보내고_부분_거절은_그_건만_버린다() throws Exception {
        EventForwarder f = batchForwarder();
        for (int i = 1; i <= 3; i++) f.enqueue(ev(i));
        server.enqueue(new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("{\"accepted\":2,\"rejected\":[{\"index\":1,\"code\":\"UNKNOWN_ITEM\",\"message\":\"x\"}]}"));
        assertThat(f.flushOnce()).isTrue();
        var req = server.takeRequest();
        assertThat(req.getPath()).isEqualTo("/v1/events/batch");
        JsonNode body = TestSupport.mapper().readTree(req.getBody().readUtf8());
        assertThat(body.get("events")).hasSize(3);
        assertThat(body.get("events").get(0).get("position").asInt()).isEqualTo(2);
        assertThat(body.get("events").get(0).get("source").asText()).isEqualTo("item_cf");
        assertThat(f.stats().get("sent")).isEqualTo(2L);
        assertThat(f.stats().get("dropped")).isEqualTo(1L);
        assertThat(f.queued()).isZero();
    }

    @Test
    void 배치_API_가_없는_서버면_단건_전송으로_바꾼다() throws Exception {
        EventForwarder f = batchForwarder();
        f.enqueue(ev(1));
        server.enqueue(new MockResponse().setResponseCode(404));
        server.enqueue(new MockResponse().setResponseCode(202));
        assertThat(f.flushOnce()).isFalse();
        assertThat(f.queued()).isEqualTo(1);              // 버리지 않고 다시 큐에
        assertThat(f.flushOnce()).isTrue();
        assertThat(server.takeRequest().getPath()).isEqualTo("/v1/events/batch");
        assertThat(server.takeRequest().getPath()).isEqualTo("/v1/events");
        assertThat(f.stats().get("sent")).isEqualTo(1L);
    }

    @Test
    void 배치_전송이_5xx_면_통째로_재시도_대기() {
        EventForwarder f = batchForwarder();
        f.enqueue(ev(1));
        f.enqueue(ev(2));
        server.enqueue(new MockResponse().setResponseCode(503));
        assertThat(f.flushOnce()).isFalse();
        assertThat(f.queued()).isEqualTo(2);
        assertThat(f.stats().get("dropped")).isEqualTo(0L);
    }

    @Test
    void 큐가_가득_차면_막지_않고_버린다() {
        ShopProperties p = TestSupport.props("http://127.0.0.1:1");
        ShopProperties small = new ShopProperties(p.recommendApi(), p.catalog(), p.defaultDisplay(), 10,
                new ShopProperties.Events(true, 50, Duration.ofSeconds(1), 2, true, "", false), p.simulator());
        EventForwarder f = new EventForwarder(new RecommendApiClient(small), small);
        for (int i = 0; i < 5; i++) f.enqueue(ev(i));
        assertThat(f.queued()).isEqualTo(2);
        assertThat(f.stats().get("dropped")).isEqualTo(3L);
    }

    @Test
    void 연결_거부여도_예외없이_큐에_남는다() throws Exception {
        ShopProperties p = TestSupport.props("http://127.0.0.1:" + TestSupport.closedPort());
        EventForwarder f = new EventForwarder(new RecommendApiClient(p), p);
        f.enqueue(ev(1));
        assertThat(f.flushOnce()).isFalse();
        assertThat(f.queued()).isEqualTo(1);
        assertThat((String) f.stats().get("lastError")).startsWith("CONNECTION_REFUSED");
    }
}

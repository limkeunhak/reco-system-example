package com.example.shop.recapi;

import com.example.shop.TestSupport;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class RecommendApiClientTest {

    MockWebServer server;
    RecommendApiClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        client = new RecommendApiClient(TestSupport.props(server.url("/").toString().replaceAll("/$", "")));
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @Test
    void 정상_응답을_파싱하고_알수없는_필드는_무시한다() throws Exception {
        server.enqueue(json(200, TestSupport.recJson("rid-1", "treatment", "item_cf", false, null, 6, 9)));

        RecCall<RecDtos.RecommendationResponse> r = client.recommendations(1, "shop_main", 15);

        assertThat(r.outcome()).isEqualTo(RecCall.Outcome.OK);
        assertThat(r.body().experiment().group()).isEqualTo("treatment");
        assertThat(r.body().modelVersion()).isEqualTo("v20261130");
        assertThat(r.body().items()).extracting(RecDtos.RecItem::itemId).containsExactly(6L, 9L);
        RecordedRequest req = server.takeRequest(1, TimeUnit.SECONDS);
        assertThat(req.getPath()).isEqualTo("/v1/recommendations?userId=1&slot=shop_main&size=15");
        // 게임 서버가 만든 requestId 를 넘겨 양쪽 로그를 같은 id 로 묶는다
        assertThat(req.getHeader("X-Request-Id")).isEqualTo(r.requestId()).startsWith("shop-");
    }

    @Test
    void 응답이_read_timeout_보다_늦으면_TIMEOUT() {
        server.enqueue(json(200, TestSupport.recJson("rid", "control", "popularity", false, null, 1))
                .setHeadersDelay(1500, TimeUnit.MILLISECONDS));

        RecCall<RecDtos.RecommendationResponse> r = client.recommendations(1, "shop_main", 10);

        assertThat(r.outcome()).isEqualTo(RecCall.Outcome.TIMEOUT);
        assertThat(r.body()).isNull();
        assertThat(r.latencyMs()).isLessThan(1200); // 1.5초를 다 기다리지 않는다
    }

    @Test
    void 서버_5xx_는_HTTP_5XX() {
        server.enqueue(json(503, "{\"code\":\"INTERNAL_ERROR\"}"));
        assertThat(client.recommendations(1, "shop_main", 10).outcome()).isEqualTo(RecCall.Outcome.HTTP_5XX);
    }

    @Test
    void 서버_4xx_는_HTTP_4XX() {
        server.enqueue(json(400, "{\"code\":\"UNKNOWN_SLOT\"}"));
        assertThat(client.recommendations(1, "nope", 10).outcome()).isEqualTo(RecCall.Outcome.HTTP_4XX);
    }

    @Test
    void 깨진_JSON_은_ERROR() {
        server.enqueue(json(200, "{not json"));
        assertThat(client.recommendations(1, "shop_main", 10).outcome()).isEqualTo(RecCall.Outcome.ERROR);
    }

    @Test
    void 서버가_떠_있지_않으면_CONNECTION_REFUSED() throws Exception {
        RecommendApiClient down = new RecommendApiClient(TestSupport.props("http://127.0.0.1:" + TestSupport.closedPort()));
        RecCall<RecDtos.RecommendationResponse> r = down.recommendations(1, "shop_main", 10);
        assertThat(r.outcome()).isEqualTo(RecCall.Outcome.CONNECTION_REFUSED);
        assertThat(r.requestId()).startsWith("shop-");
    }

    @Test
    void 연관상품_경로와_이벤트_전송() throws Exception {
        server.enqueue(json(200, "{\"requestId\":\"r\",\"itemId\":7,\"fallback\":true,\"fallbackReason\":\"NO_CANDIDATES\",\"items\":[]}"));
        server.enqueue(new MockResponse().setResponseCode(202).setBody("{\"accepted\":true}"));

        var s = client.similar(7, 11);
        assertThat(s.ok()).isTrue();
        assertThat(s.body().fallbackReason()).isEqualTo("NO_CANDIDATES");
        assertThat(server.takeRequest().getPath()).isEqualTo("/v1/items/7/similar?size=11");

        assertThat(client.postEvent(Map.of("userId", 1, "itemId", 7, "eventType", "click")).outcome()).isEqualTo(RecCall.Outcome.OK);
        RecordedRequest ev = server.takeRequest();
        assertThat(ev.getMethod()).isEqualTo("POST");
        assertThat(ev.getPath()).isEqualTo("/v1/events");
        assertThat(ev.getBody().readUtf8()).contains("\"eventType\":\"click\"");
    }

    static MockResponse json(int code, String body) {
        return new MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body);
    }
}

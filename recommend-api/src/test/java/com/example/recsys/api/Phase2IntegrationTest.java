package com.example.recsys.api;

import com.example.recsys.api.config.ServingConfigHolder;
import com.example.recsys.api.service.RecCaches;
import com.example.recsys.api.service.RecommendationService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 2단계 연동: 운영 콘솔 설정(캠페인 pin/block, 슬롯 정책) 반영, 모델 서버 재랭킹과 장애 시 fallback, 노출 빈도 제한.
 * admin-console 과 model-server 는 JDK 내장 HttpServer 로 만든 스텁이 대신한다 (응답·지연·장애를 테스트에서 조절).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:phase2;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.sql.init.data-locations=classpath:test-data.sql",
        "recsys.model.refresh-interval-ms=3600000",
        "recsys.admin-console.enabled=true",
        "recsys.admin-console.refresh-interval-ms=3600000",
        "recsys.model-server.enabled=true",
        "recsys.model-server.timeout-ms=100",
        "recsys.redis.enabled=false",
        "recsys.warm-up.rounds=1",  // 워밍업 경로도 테스트에서 한 번은 탄다
        "logging.file.name=build/test-logs/phase2.log"
})
@AutoConfigureMockMvc
class Phase2IntegrationTest {

    // ── 스텁 서버 ──
    static final HttpServer STUB;
    static final AtomicReference<String> CONFIG = new AtomicReference<>();
    static final AtomicReference<String> RERANK_MODE = new AtomicReference<>("reverse"); // reverse | slow | error | nomodel | mismatch
    static final AtomicInteger RERANK_CALLS = new AtomicInteger();

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        STUB.createContext("/internal/serving-config", ex -> {
            String body = CONFIG.get();
            if (body == null) { respond(ex, 503, "{}"); return; }
            respond(ex, 200, body);
        });
        STUB.createContext("/v1/rerank", Phase2IntegrationTest::rerank);
        STUB.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        STUB.start();
    }

    @TempDir
    static Path eventsDir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String base = "http://localhost:" + STUB.getAddress().getPort();
        r.add("recsys.admin-console.base-url", () -> base);
        r.add("recsys.model-server.base-url", () -> base);
        r.add("recsys.events.dir", () -> eventsDir.toString());
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ServingConfigHolder config;
    @Autowired RecommendationService service;
    @Autowired RecCaches caches;
    @Autowired CircuitBreakerRegistry cbRegistry;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    @BeforeEach
    void setUp() {
        RERANK_MODE.set("reverse");
        CONFIG.set(config(""));
        config.refresh();
        caches.invalidateAll();
        cbRegistry.circuitBreaker("modelServer").reset();
    }

    @AfterEach
    void tearDown() {
        cbRegistry.circuitBreaker("modelServer").reset();
    }

    /** 슬롯 shop_main(재랭킹 on, 카테고리당 3), freq_test(빈도 제한 1) + 캠페인 JSON + 50/50 실험 */
    private static String config(String campaignsJson) {
        return """
            {"configVersion":"cfg-%d","generatedAt":"2026-12-01T00:00:00",
             "slots":[
               {"slotId":"shop_main","displayName":"상점","defaultSize":4,"maxPerCategory":3,"allowedCategories":[],"strategy":"EXPERIMENT","rerankEnabled":true,"frequencyCap":0,"enabled":true},
               {"slotId":"freq_test","displayName":"빈도","defaultSize":4,"maxPerCategory":10,"allowedCategories":[],"strategy":"item_cf","rerankEnabled":false,"frequencyCap":1,"enabled":true},
               {"slotId":"off","displayName":"꺼짐","defaultSize":4,"maxPerCategory":3,"allowedCategories":[],"strategy":"EXPERIMENT","rerankEnabled":false,"frequencyCap":0,"enabled":false}],
             "campaigns":[%s],
             "experiment":{"name":"rec-algo-v1","salt":"rec-algo-v1","groups":[
               {"name":"control","algorithm":"popularity","bucketFrom":0,"bucketTo":49},
               {"name":"treatment","algorithm":"item_cf","bucketFrom":50,"bucketTo":99}]}}
            """.formatted(campaignsJson.hashCode(), campaignsJson);
    }

    private static final String PIN_BLOCK = """
        {"campaignId":7,"name":"겨울 기획전","slotId":"shop_main","startAt":"2000-01-01T00:00:00","endAt":"2099-01-01T00:00:00",
         "priority":1,"targetPayTiers":[],"items":[{"itemId":12,"action":"PIN","pinPosition":1},{"itemId":1,"action":"BLOCK"}]}""";

    private static final String WHALE_ONLY = """
        {"campaignId":8,"name":"고래 전용","slotId":null,"startAt":"2000-01-01T00:00:00","endAt":"2099-01-01T00:00:00",
         "priority":1,"targetPayTiers":["WHALE"],"items":[{"itemId":9,"action":"PIN","pinPosition":1}]}""";

    private long treatmentUser(boolean even) {
        return LongStream.rangeClosed(1, 50).filter(u -> (u % 2 == 0) == even)
                .filter(u -> service.assignment(u).group().equals("treatment")).findFirst().orElseThrow();
    }

    private JsonNode get(String url) throws Exception {
        return json.readTree(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private static List<Long> ids(JsonNode res) {
        List<Long> out = new ArrayList<>();
        res.get("items").forEach(n -> out.add(n.get("itemId").asLong()));
        return out;
    }

    @Test
    void campaignPinAndBlockAreApplied() throws Exception {
        long u = treatmentUser(true);
        List<Long> before = ids(get("/v1/recommendations?userId=" + u));
        assertThat(before).contains(1L).doesNotContain(12L);

        CONFIG.set(config(PIN_BLOCK));
        assertThat(config.refresh()).isTrue(); // 재시작 없이 반영
        JsonNode res = get("/v1/recommendations?userId=" + u);
        assertThat(ids(res).get(0)).isEqualTo(12L);
        assertThat(res.get("items").get(0).get("source").asText()).isEqualTo("campaign_pin");
        assertThat(ids(res)).doesNotContain(1L).hasSize(4); // 슬롯 기본 개수 4
        assertThat(res.get("matchedCampaigns").get(0).asLong()).isEqualTo(7L);
    }

    @Test
    void campaignTargetingUsesUserProfile() throws Exception {
        CONFIG.set(config(WHALE_ONLY));
        config.refresh();
        assertThat(ids(get("/v1/recommendations?userId=" + treatmentUser(true))).get(0)).isEqualTo(9L);   // 짝수 = WHALE
        assertThat(ids(get("/v1/recommendations?userId=" + treatmentUser(false))).get(0)).isNotEqualTo(9L); // 홀수 = NONE
    }

    @Test
    void modelServerRerankIsAppliedForTreatmentButNotControl() throws Exception {
        long u = treatmentUser(true);
        JsonNode res = get("/v1/recommendations?userId=" + u);
        assertThat(res.get("rerank").get("applied").asBoolean()).isTrue();
        assertThat(res.get("rerank").get("modelServerVersion").asText()).isEqualTo("stub-v1");
        // 스텁은 순서를 뒤집는다: 후보 1,2,3,5 → 5,3,2,1
        assertThat(ids(res)).startsWith(5L, 3L, 2L, 1L);

        long control = LongStream.rangeClosed(1, 50).filter(x -> service.assignment(x).group().equals("control")).findFirst().orElseThrow();
        JsonNode c = get("/v1/recommendations?userId=" + control);
        assertThat(c.get("rerank").get("applied").asBoolean()).isFalse();
        assertThat(c.get("rerank").get("reason").asText()).isEqualTo("CONTROL_GROUP");
    }

    @Test
    void modelServerTimeoutErrorAndCircuitFallBackToBatchOrder() throws Exception {
        long u = treatmentUser(true);
        RERANK_MODE.set("slow"); // 300ms 지연 > 타임아웃 100ms
        long t0 = System.nanoTime();
        JsonNode res = get("/v1/recommendations?userId=" + u);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(res.get("rerank").get("reason").asText()).isEqualTo("TIMEOUT");
        assertThat(ids(res)).startsWith(1L, 2L, 3L);   // 배치 순서 그대로
        assertThat(ms).isLessThan(290);                // 모델 서버를 끝까지 기다리지 않았다

        RERANK_MODE.set("error");
        assertThat(get("/v1/recommendations?userId=" + u).get("rerank").get("reason").asText()).isEqualTo("ERROR");

        // 연속 실패 → 서킷 OPEN → 모델 서버를 아예 부르지 않는다
        for (int i = 0; i < 6; i++) get("/v1/recommendations?userId=" + u);
        int callsBefore = RERANK_CALLS.get();
        JsonNode open = get("/v1/recommendations?userId=" + u);
        assertThat(open.get("rerank").get("reason").asText()).isEqualTo("CIRCUIT_OPEN");
        assertThat(open.get("items")).hasSize(4);
        assertThat(RERANK_CALLS.get()).isEqualTo(callsBefore);
    }

    /** 4단계 리뷰 #2 회귀: 모델이 없는 model-server 의 200 응답은 재랭킹 성공이 아니다 / 버전 불일치는 표시한다 */
    @Test
    void modelServerWithoutModelIsNotCountedAsSuccess() throws Exception {
        long u = treatmentUser(true);
        RERANK_MODE.set("nomodel");
        JsonNode res = get("/v1/recommendations?userId=" + u);
        assertThat(res.get("rerank").get("applied").asBoolean()).isFalse();
        assertThat(res.get("rerank").get("reason").asText()).isEqualTo("NO_MODEL");
        assertThat(ids(res)).startsWith(1L, 2L, 3L); // 배치 순서
        assertThat(meters.counter("recsys.model_server.calls", "outcome", "no_model").count()).isPositive();

        RERANK_MODE.set("mismatch");
        JsonNode mm = get("/v1/recommendations?userId=" + u);
        assertThat(mm.get("rerank").get("applied").asBoolean()).isTrue();
        assertThat(mm.get("rerank").get("versionMismatch").asBoolean()).isTrue();
        assertThat(meters.counter("recsys.model_server.calls", "outcome", "version_mismatch").count()).isPositive();
    }

    /** 4단계 리뷰 #10 회귀: PIN 이 보충된 인기 상품을 밀어내면 최종 목록엔 인기도가 없으므로 fallback 이 아니다 */
    @Test
    void pinThatDisplacesPopularFillIsNotFallback() throws Exception {
        long u = treatmentUser(true);
        RERANK_MODE.set("error"); // 배치 순서 그대로 (재랭킹 영향 제거)
        JsonNode before = get("/v1/recommendations?userId=" + u + "&size=5"); // 후보 1,2,3,5 + 인기 1개 보충
        assertThat(before.get("fallbackReason").asText()).isEqualTo("INSUFFICIENT_CANDIDATES");
        CONFIG.set(config("""
            {"campaignId":9,"name":"pin","slotId":"shop_main","startAt":"2000-01-01T00:00:00","endAt":"2099-01-01T00:00:00",
             "priority":1,"targetPayTiers":[],"items":[{"itemId":12,"action":"PIN","pinPosition":1}]}"""));
        config.refresh();
        JsonNode after = get("/v1/recommendations?userId=" + u + "&size=5");
        assertThat(ids(after)).containsExactly(12L, 1L, 2L, 3L, 5L);
        assertThat(after.get("fallback").asBoolean()).isFalse();
    }

    @Test
    void frequencyCapHidesItemShownTooOftenToday() throws Exception {
        long u = treatmentUser(true);
        assertThat(ids(get("/v1/recommendations?userId=" + u + "&slot=freq_test"))).contains(1L);
        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":" + u + ",\"itemId\":1,\"eventType\":\"impression\",\"slot\":\"freq_test\"}"))
                .andExpect(status().isAccepted());
        assertThat(ids(get("/v1/recommendations?userId=" + u + "&slot=freq_test"))).doesNotContain(1L);
        // 다른 슬롯(빈도 제한 없음)에는 영향 없음
        RERANK_MODE.set("error");
        assertThat(ids(get("/v1/recommendations?userId=" + u + "&slot=shop_main"))).contains(1L);
    }

    @Test
    void disabledAndUnknownSlots() throws Exception {
        JsonNode off = get("/v1/recommendations?userId=1&slot=off");
        assertThat(off.get("fallbackReason").asText()).isEqualTo("SLOT_DISABLED");
        assertThat(off.get("items")).isEmpty();
        // yml 기본 슬롯(consumable_shop)은 운영 콘솔 설정에 없으므로 이제 모르는 슬롯
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/recommendations")
                .param("userId", "1").param("slot", "consumable_shop")).andExpect(status().isBadRequest());
    }

    @Test
    void adminConsoleDownKeepsLastKnownConfig() throws Exception {
        CONFIG.set(config(PIN_BLOCK));
        config.refresh();
        String version = config.current().configVersion();
        CONFIG.set(null); // 이제 503
        assertThat(config.refresh()).isFalse();
        assertThat(config.lastRefreshFailed()).isTrue();
        assertThat(config.current().configVersion()).isEqualTo(version);
        assertThat(ids(get("/v1/recommendations?userId=" + treatmentUser(true))).get(0)).isEqualTo(12L);
        assertThat(get("/admin/stats").get("dependencies").get("adminConsole").get("lastRefreshFailed").asBoolean()).isTrue();
    }

    // ── 스텁 model-server: 받은 후보 순서를 뒤집어 돌려준다 ──
    private static void rerank(HttpExchange ex) throws IOException {
        RERANK_CALLS.incrementAndGet();
        String mode = RERANK_MODE.get();
        if (mode.equals("slow")) {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        if (mode.equals("error")) { respond(ex, 500, "{\"detail\":\"boom\"}"); return; }
        String version = mode.equals("nomodel") ? "null" : "\"stub-v1\"";
        String mismatch = mode.equals("mismatch") ? "true" : "false";
        JsonNode req = new ObjectMapper().readTree(ex.getRequestBody());
        List<String> items = new ArrayList<>();
        int n = req.get("candidates").size();
        for (int i = n - 1; i >= 0; i--) {
            items.add("{\"itemId\":" + req.get("candidates").get(i).get("itemId").asLong() + ",\"score\":" + (n - i) + "}");
        }
        try {
            respond(ex, 200, "{\"modelVersion\":" + version + ",\"versionMismatch\":" + mismatch + ",\"items\":[" + String.join(",", items) + "]}");
        } catch (IOException ignored) {
            // 클라이언트가 타임아웃으로 먼저 끊은 경우
        }
    }

    private static void respond(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        try (var os = ex.getResponseBody()) { os.write(b); }
    }
}

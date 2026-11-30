package com.example.recsys.api;

import com.example.recsys.api.model.ActiveModelHolder;
import com.example.recsys.api.repository.ChaosMonkey;
import com.example.recsys.api.service.RecCaches;
import com.example.recsys.api.service.RecommendationService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 전체 스프링 컨텍스트 + H2 인메모리 DB 로 API 를 끝에서 끝까지 검증한다.
 * 데이터: src/test/resources/test-data.sql (모델 버전 v1)
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:apitest;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.sql.init.data-locations=classpath:test-data.sql",
        "recsys.model.refresh-interval-ms=3600000",   // 자동 폴링 대신 테스트에서 직접 refresh()
        "logging.file.name=build/test-logs/recommend-api.log",
        // 1단계 동작 검증: 외부 의존(운영 콘솔, 모델 서버, Redis)을 끄고 application.yml 기본값으로 돈다
        "recsys.admin-console.enabled=false",
        "recsys.model-server.enabled=false",
        "recsys.redis.enabled=false",
        "recsys.warm-up.rounds=1"  // 워밍업 경로도 테스트에서 한 번은 탄다
})
@AutoConfigureMockMvc
@AutoConfigureObservability // 테스트에선 기본적으로 메트릭 내보내기(prometheus)가 꺼져 있어 켠다
class RecommendApiIntegrationTest {

    @TempDir
    static Path eventsDir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("recsys.events.dir", () -> eventsDir.toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired RecommendationService service;
    @Autowired ActiveModelHolder holder;
    @Autowired RecCaches caches;
    @Autowired ChaosMonkey chaos;
    @Autowired CircuitBreakerRegistry cbRegistry;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    @AfterEach
    void reset() {
        chaos.configure(0, 0);
        cbRegistry.circuitBreaker("servingDb").reset();
        caches.invalidateAll();
    }

    private long userIn(String group, long from, long to) {
        return LongStream.rangeClosed(from, to).filter(u -> service.assignment(u).group().equals(group)).findFirst().orElseThrow();
    }

    private JsonNode getJson(String url) throws Exception {
        String body = mvc.perform(get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }

    private List<Long> itemIds(JsonNode res) {
        List<Long> ids = new ArrayList<>();
        res.get("items").forEach(n -> ids.add(n.get("itemId").asLong()));
        return ids;
    }

    @Test
    void treatmentUserGetsFilteredPersonalizedItemsWithMetadata() throws Exception {
        long u = userIn("treatment", 1, 50);
        mvc.perform(get("/v1/recommendations").param("userId", String.valueOf(u)).param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.modelVersion").value("v1"))
                .andExpect(jsonPath("$.experiment.group").value("treatment"))
                .andExpect(jsonPath("$.experiment.algorithm").value("item_cf"))
                .andExpect(jsonPath("$.items[0].source").value("item_cf"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
        JsonNode res = getJson("/v1/recommendations?userId=" + u + "&size=5");
        List<Long> ids = itemIds(res);
        assertThat(ids).hasSize(5).doesNotContain(11L);           // 판매종료 필터
        assertThat(ids.subList(0, 3)).containsExactly(1L, 2L, 3L); // 코스튬 3개 = 카테고리 상한(3)
        assertThat(ids.get(3)).isEqualTo(5L);                       // 그 다음 펫
        // 후보 4개(1,2,3,5) 로는 5개를 못 채우므로 인기도로 보충 → INSUFFICIENT_CANDIDATES
        assertThat(res.get("fallback").asBoolean()).isTrue();
        assertThat(res.get("fallbackReason").asText()).isEqualTo("INSUFFICIENT_CANDIDATES");
    }

    @Test
    void controlUserGetsPopularityWithoutFallbackFlag() throws Exception {
        long u = userIn("control", 1, 50);
        JsonNode res = getJson("/v1/recommendations?userId=" + u + "&size=3");
        assertThat(res.get("experiment").get("algorithm").asText()).isEqualTo("popularity");
        assertThat(res.get("fallback").asBoolean()).isFalse();
        assertThat(itemIds(res)).containsExactly(10L, 9L, 8L);
    }

    @Test
    void coldStartUserFallsBackToPopularity() throws Exception {
        long u = userIn("treatment", 1000, 2000); // 후보 없는 유저
        JsonNode res = getJson("/v1/recommendations?userId=" + u + "&size=4");
        assertThat(res.get("fallback").asBoolean()).isTrue();
        assertThat(res.get("fallbackReason").asText()).isEqualTo("NO_CANDIDATES");
        assertThat(res.get("items")).hasSize(4);
        res.get("items").forEach(n -> assertThat(n.get("source").asText()).isEqualTo("popularity"));
    }

    @Test
    void invalidRequestsReturnConsistentErrors() throws Exception {
        mvc.perform(get("/v1/recommendations").param("userId", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
        mvc.perform(get("/v1/recommendations").param("userId", "1").param("size", "51"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        mvc.perform(get("/v1/recommendations"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        mvc.perform(get("/v1/recommendations").param("userId", "1").param("slot", "nope"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_SLOT"));
        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content("{\"userId\":1}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details").isArray());
    }

    @Test
    void similarItemsFilterAndFallback() throws Exception {
        JsonNode res = getJson("/v1/items/1/similar?size=4");
        List<Long> ids = itemIds(res);
        assertThat(ids.subList(0, 2)).containsExactly(2L, 3L); // 11 은 판매종료라 제외
        assertThat(ids).doesNotContain(1L, 11L);
        assertThat(res.get("fallbackReason").asText()).isEqualTo("INSUFFICIENT_CANDIDATES");
        // 유사도 없는 상품 → 같은 카테고리(PET) 인기 상품이 먼저
        JsonNode pet = getJson("/v1/items/5/similar?size=2");
        assertThat(pet.get("fallbackReason").asText()).isEqualTo("NO_CANDIDATES");
        assertThat(itemIds(pet)).containsExactly(6L, 10L);
        mvc.perform(get("/v1/items/999/similar")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ITEM_NOT_FOUND"));
    }

    @Test
    void purchaseEventIsLoggedAndImmediatelyFiltersOneTimeItem() throws Exception {
        long u = userIn("treatment", 1, 50);
        assertThat(itemIds(getJson("/v1/recommendations?userId=" + u + "&size=3"))).contains(1L);

        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":" + u + ",\"itemId\":1,\"eventType\":\"PURCHASE\",\"slot\":\"shop_main\",\"modelVersion\":\"v1\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.eventId").isNotEmpty());

        assertThat(itemIds(getJson("/v1/recommendations?userId=" + u + "&size=3"))).doesNotContain(1L);
        try (var files = Files.list(eventsDir)) {
            String content = Files.readString(files.findFirst().orElseThrow());
            assertThat(content).contains("\"event_type\":\"purchase\"").contains("\"user_id\":" + u);
        }
        jdbc.update("DELETE FROM user_owned_item WHERE user_id = ?", u);
    }

    @Test
    void hotSwapsModelVersionWithoutRestart() throws Exception {
        jdbc.update("INSERT INTO model_version (version, status, created_at) VALUES ('v2', 'STAGED', CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO rec_popular_item (model_version, rank_no, item_id, score) VALUES ('v2', 1, 12, 1.0), ('v2', 2, 7, 0.5)");
        try {
            jdbc.update("UPDATE active_model_version SET version = 'v2', previous_version = 'v1' WHERE id = 1");
            assertThat(holder.refresh()).isTrue();
            long u = userIn("control", 1, 50);
            JsonNode res = getJson("/v1/recommendations?userId=" + u + "&size=2");
            assertThat(res.get("modelVersion").asText()).isEqualTo("v2");
            assertThat(itemIds(res)).containsExactly(12L, 7L);

            // 데이터가 빈 버전으로 포인터가 바뀌면 전환을 거부하고 v2 유지
            jdbc.update("UPDATE active_model_version SET version = 'v-empty' WHERE id = 1");
            assertThat(holder.refresh()).isFalse();
            assertThat(holder.current().orElseThrow().version()).isEqualTo("v2");
        } finally {
            jdbc.update("UPDATE active_model_version SET version = 'v1', previous_version = NULL WHERE id = 1");
            holder.refresh();
        }
    }

    /**
     * 리뷰 #1 회귀: 새 버전 후보에 "카탈로그가 아직 모르는 신상품" 이 있어도 전환 즉시 추천에 나와야 한다.
     * (예전엔 카탈로그가 60초 주기로만 갱신돼, 그동안 신상품은 unknown_item 으로 걸러졌다. 기존 핫스왑 테스트는 이미 있는 상품만 써서 못 잡았다)
     */
    @Test
    void switchingToVersionWithNewItemRefreshesCatalogFirst() throws Exception {
        jdbc.update("INSERT INTO item (item_id, name, category, price, on_sale, one_time, updated_at) "
                + "VALUES (13, '신상 패키지', 'PACKAGE', 9900, TRUE, FALSE, CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO model_version (version, status, created_at) VALUES ('v3', 'STAGED', CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO rec_popular_item (model_version, rank_no, item_id, score) VALUES ('v3', 1, 13, 1.0), ('v3', 2, 10, 0.5)");
        try {
            jdbc.update("UPDATE active_model_version SET version = 'v3', previous_version = 'v1' WHERE id = 1");
            assertThat(holder.refresh()).isTrue();
            long u = userIn("control", 1, 50);
            assertThat(itemIds(getJson("/v1/recommendations?userId=" + u + "&size=2"))).containsExactly(13L, 10L);
            mvc.perform(get("/v1/items/13/similar")).andExpect(status().isOk()); // 예전엔 404 ITEM_NOT_FOUND
        } finally {
            jdbc.update("UPDATE active_model_version SET version = 'v1', previous_version = NULL WHERE id = 1");
            jdbc.update("DELETE FROM rec_popular_item WHERE model_version = 'v3'");
            jdbc.update("DELETE FROM model_version WHERE version = 'v3'");
            jdbc.update("DELETE FROM item WHERE item_id = 13");
            holder.refresh();
        }
    }

    /** 리뷰 #3 회귀 + 3단계 이벤트 필드: 미래 시각 거부, position/source 는 원천 로그(JSONL)에 남는다 */
    @Test
    void eventTimestampValidationAndAttributionFields() throws Exception {
        String future = java.time.LocalDateTime.now().plusHours(1).withNano(0).toString();
        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":1,\"itemId\":7,\"eventType\":\"click\",\"ts\":\"" + future + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TS"));
        // 시계 오차 2분은 허용
        String skew = java.time.LocalDateTime.now().plusMinutes(2).withNano(0).toString();
        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":1,\"itemId\":7,\"eventType\":\"click\",\"ts\":\"" + skew + "\"}"))
                .andExpect(status().isAccepted());
        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":991,\"itemId\":8,\"eventType\":\"impression\",\"slot\":\"shop_main\","
                                + "\"requestId\":\"shop-abc\",\"modelVersion\":\"v1\",\"experimentGroup\":\"treatment\","
                                + "\"position\":3,\"source\":\"campaign_pin\"}"))
                .andExpect(status().isAccepted());
        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":1,\"itemId\":8,\"eventType\":\"click\",\"position\":0}"))
                .andExpect(status().isBadRequest());
        String all;
        try (var files = Files.list(eventsDir)) {
            all = files.map(f -> { try { return Files.readString(f); } catch (java.io.IOException e) { throw new RuntimeException(e); } })
                    .reduce("", String::concat);
        }
        assertThat(all).contains("\"position\":3").contains("\"source\":\"campaign_pin\"")
                .contains("\"experiment_group\":\"treatment\"").contains("\"request_id\":\"shop-abc\"");
    }

    /** 4단계 리뷰 #8 회귀: 슬롯 확인과 사용이 한 스냅샷 — 없는 슬롯이면 서비스가 직접 400(NPE 500 이 아님) */
    @Test
    void unknownSlotIsRejectedInsideServiceSnapshot() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.recommend(1, "removed_slot", 5))
                .isInstanceOf(com.example.recsys.api.web.ApiException.class)
                .hasMessageContaining("removed_slot");
    }

    /** 3단계: 배치 수집 — 건별 부분 성공, 크기 제한 */
    @Test
    void eventBatchAcceptsValidAndReportsRejectedPerItem() throws Exception {
        String future = java.time.LocalDateTime.now().plusHours(2).withNano(0).toString();
        String body = "{\"events\":["
                + "{\"userId\":1,\"itemId\":7,\"eventType\":\"impression\",\"position\":1,\"source\":\"item_cf\"},"
                + "{\"userId\":1,\"itemId\":99999,\"eventType\":\"impression\"},"            // 없는 상품
                + "{\"userId\":0,\"itemId\":7,\"eventType\":\"click\"},"                   // 검증 실패
                + "{\"userId\":1,\"itemId\":7,\"eventType\":\"click\",\"ts\":\"" + future + "\"},"  // 미래 시각
                + "{\"userId\":2,\"itemId\":8,\"eventType\":\"click\",\"position\":2}]}";
        mvc.perform(post("/v1/events/batch").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(2))
                .andExpect(jsonPath("$.rejected.length()").value(3))
                .andExpect(jsonPath("$.rejected[0].index").value(1))
                .andExpect(jsonPath("$.rejected[0].code").value("UNKNOWN_ITEM"))
                .andExpect(jsonPath("$.rejected[1].code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.rejected[2].code").value("INVALID_TS"));
        mvc.perform(post("/v1/events/batch").contentType(MediaType.APPLICATION_JSON).content("{\"events\":[]}"))
                .andExpect(status().isBadRequest());
        String big = "{\"events\":[" + String.join(",", java.util.Collections.nCopies(501,
                "{\"userId\":1,\"itemId\":7,\"eventType\":\"impression\"}")) + "]}";
        mvc.perform(post("/v1/events/batch").contentType(MediaType.APPLICATION_JSON).content(big))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BATCH_TOO_LARGE"));
    }

    @Test
    void circuitBreakerOpensOnDbFailuresAndStillServes() throws Exception {
        chaos.configure(1.0, 0);
        long u = userIn("treatment", 1, 50);
        String reason = null;
        for (int i = 0; i < 15; i++) {
            JsonNode res = getJson("/v1/recommendations?userId=" + u + "&size=3");
            assertThat(res.get("items")).hasSize(3); // 장애 중에도 응답은 나간다
            reason = res.get("fallbackReason").asText();
        }
        assertThat(reason).isEqualTo("CIRCUIT_OPEN");
        assertThat(cbRegistry.circuitBreaker("servingDb").getState().name()).isEqualTo("OPEN");
        // 리뷰 #8 회귀: 보유 상품 조회 실패(fail-open)를 메트릭으로 남긴다
        var failOpen = meters.find("recsys.fail_open").tag("dependency", "owned_items").counter();
        assertThat(failOpen).isNotNull();
        assertThat(failOpen.count()).isPositive();
    }

    @Test
    void actuatorExposesHealthAndCustomMetrics() throws Exception {
        getJson("/v1/recommendations?userId=1");
        mvc.perform(get("/actuator/health")).andExpect(status().isOk())
                .andExpect(jsonPath("$.components.recommendationModel.status").value("UP"))
                .andExpect(jsonPath("$.components.recommendationModel.details.version").value("v1"));
        String prom = mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(prom).contains("recsys_recommendations_total").contains("recsys_recommendation_latency_seconds_bucket")
                .contains("cache_gets_total");
        mvc.perform(get("/admin/model")).andExpect(status().isOk()).andExpect(jsonPath("$.serving.version").value("v1"));
    }
}

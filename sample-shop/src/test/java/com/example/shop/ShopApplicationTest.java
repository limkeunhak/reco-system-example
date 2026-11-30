package com.example.shop;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** recommend-api 가 꺼져 있는 상태로 전체 앱을 띄워 화면용 API 가 정상 동작하는지 */
@SpringBootTest
@AutoConfigureMockMvc
class ShopApplicationTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        r.add("shop.recommend-api.base-url", () -> {
            try {
                return "http://127.0.0.1:" + TestSupport.closedPort();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        r.add("shop.events.local-log", () -> "");
        r.add("shop.simulator.history-dir", () -> "");
    }

    @Autowired
    MockMvc mvc;

    @Test
    void 추천_서버가_꺼져_있어도_상점_화면_응답이_나온다() throws Exception {
        mvc.perform(get("/api/shop").header("X-User-Id", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cards", hasSize(10)))
                .andExpect(jsonPath("$.meta.bffFallback").value(true))
                .andExpect(jsonPath("$.meta.bffFallbackReason").value("CONNECTION_REFUSED"))
                .andExpect(jsonPath("$.meta.message").value(containsString("추천 서버 응답 없음")))
                .andExpect(jsonPath("$.cards[0].source").value("bff_default"));
    }

    @Test
    void 구매하면_재화가_줄고_1회성_상품이_다음_진열에서_빠진다() throws Exception {
        mvc.perform(post("/api/users/990001/reset")).andExpect(status().isOk());
        mvc.perform(post("/api/purchase").header("X-User-Id", "990001").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"itemId\":2,\"slot\":\"shop_main\",\"position\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.goldAfter").value(17_000));
        mvc.perform(get("/api/shop").header("X-User-Id", "990001"))
                .andExpect(jsonPath("$.cards[?(@.itemId == 2)]", hasSize(0)));
        mvc.perform(post("/api/purchase").header("X-User-Id", "990001").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"itemId\":2}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_OWNED"));
    }

    @Test
    void 이벤트_배치와_AB_집계() throws Exception {
        mvc.perform(post("/api/ab-stats/reset")).andExpect(status().isOk());
        mvc.perform(post("/api/events").header("X-User-Id", "9").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"events\":[{\"eventType\":\"impression\",\"itemId\":1,\"requestId\":\"r1\",\"slot\":\"shop_main\",\"position\":1},"
                                + "{\"eventType\":\"impression\",\"itemId\":1,\"requestId\":\"r1\",\"slot\":\"shop_main\",\"position\":1},"
                                + "{\"eventType\":\"click\",\"itemId\":1,\"requestId\":\"r1\",\"slot\":\"shop_main\",\"position\":1}]}"))
                .andExpect(jsonPath("$.accepted").value(2))
                .andExpect(jsonPath("$.duplicates").value(1));
        mvc.perform(get("/api/ab-stats"))
                .andExpect(jsonPath("$.byGroup[0].key").value("(none)"))
                .andExpect(jsonPath("$.byGroup[0].ctr").value(1.0));
    }

    @Test
    void 로그인_없으면_401_과_정적_화면() throws Exception {
        mvc.perform(get("/api/shop")).andExpect(status().isUnauthorized());
        mvc.perform(get("/index.html")).andExpect(status().isOk()).andExpect(content().string(containsString("<script src=\"app.js\">")));
        mvc.perform(get("/api/users")).andExpect(jsonPath("$", hasSize(5)));
    }
}

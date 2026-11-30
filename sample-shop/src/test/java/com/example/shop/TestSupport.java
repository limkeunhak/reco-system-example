package com.example.shop;

import com.example.shop.catalog.Catalog;
import com.example.shop.config.ShopProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 테스트용 설정/객체 생성 도우미 (스프링 컨텍스트 없이 빠르게) */
public final class TestSupport {
    private TestSupport() {}

    public static final List<Long> MAIN_DEFAULT = List.of(1L, 2L, 3L, 4L, 6L, 10L, 18L, 13L, 9L, 17L, 15L, 21L, 23L, 16L, 7L);

    public static ShopProperties props(String baseUrl) {
        return props(baseUrl, true);
    }

    public static ShopProperties props(String baseUrl, boolean forward) {
        return new ShopProperties(
                new ShopProperties.RecommendApi(baseUrl, Duration.ofMillis(200), Duration.ofMillis(300), Duration.ofMillis(500)),
                new ShopProperties.CatalogSource("", Duration.ofSeconds(30)),
                Map.of("shop_main", MAIN_DEFAULT,
                        "consumable_shop", List.of(3L, 5L, 8L, 10L, 12L, 14L, 17L, 20L, 25L, 29L)),
                10,
                new ShopProperties.Events(forward, 50, Duration.ofSeconds(1), 100, true, "", false),  // 단건 모드 (배치 모드는 batchProps)
                new ShopProperties.Simulator("", 2000));
    }

    /** 배치 API 모드 설정 */
    public static ShopProperties batchProps(String baseUrl) {
        ShopProperties p = props(baseUrl);
        return new ShopProperties(p.recommendApi(), p.catalog(), p.defaultDisplay(), p.displaySize(),
                new ShopProperties.Events(true, 50, Duration.ofSeconds(1), 100, true, "", true), p.simulator());
    }

    public static Catalog catalog() {
        return new Catalog(props("http://localhost:1"));
    }

    public static ObjectMapper mapper() {
        return new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /** 아무도 듣고 있지 않은 포트 → 연결 거부 재현 */
    public static int closedPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /** recommend-api 정상 응답 예시 (실제 계약 + 2단계에서 생길 수 있는 알 수 없는 필드 포함) */
    public static String recJson(String requestId, String group, String algorithm, boolean fallback, String reason, long... itemIds) {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < itemIds.length; i++) {
            if (i > 0) items.append(',');
            items.append("{\"itemId\":").append(itemIds[i]).append(",\"name\":\"x\",\"category\":\"PET\",\"price\":1000,\"score\":")
                    .append(0.9 - i * 0.01).append(",\"source\":\"").append(algorithm).append("\",\"futureField\":1}");
        }
        return "{\"requestId\":\"" + requestId + "\",\"userId\":1,\"slot\":\"shop_main\",\"modelVersion\":\"v20261130\","
                + "\"experiment\":{\"experiment\":\"rec-algo-v1\",\"group\":\"" + group + "\",\"algorithm\":\"" + algorithm + "\",\"bucket\":77},"
                + "\"fallback\":" + fallback + (reason == null ? "" : ",\"fallbackReason\":\"" + reason + "\"")
                + ",\"items\":[" + items + "],\"servedAt\":\"2026-11-30T01:02:03Z\",\"newTopLevelField\":{\"a\":1}}";
    }
}

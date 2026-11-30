package com.example.shop.recapi;

import com.example.shop.config.ShopProperties;
import com.example.shop.recapi.RecDtos.RecommendationResponse;
import com.example.shop.recapi.RecDtos.SimilarItemsResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * recommend-api HTTP 클라이언트.
 *
 * 타임아웃을 짧게(기본 connect 200ms / read 300ms) 두는 이유:
 *  - 상점 화면 응답 전체에 예산이 있다. 추천이 늦으면 "추천 없이 기본 진열"이 "느린 화면"보다 낫다.
 *  - 느린 의존 서비스를 오래 기다리면 게임 서버 스레드가 묶여 추천과 무관한 기능(로그인, 구매)까지 같이 느려진다.
 * 이벤트 전송은 비동기 백그라운드라 화면을 막지 않으므로 타임아웃을 조금 더 길게(event-timeout) 쓴다.
 */
@Component
public class RecommendApiClient {

    private static final Logger log = LoggerFactory.getLogger(RecommendApiClient.class);
    public static final String REQUEST_ID_HEADER = "X-Request-Id";

    private final RestClient client;
    private final RestClient eventClient;
    private final String baseUrl;

    public RecommendApiClient(ShopProperties props) {
        ShopProperties.RecommendApi cfg = props.recommendApi();
        this.baseUrl = cfg.baseUrl();
        this.client = build(cfg.baseUrl(), cfg.connectTimeout(), cfg.readTimeout());
        this.eventClient = build(cfg.baseUrl(), cfg.connectTimeout(), cfg.eventTimeout());
    }

    private static RestClient build(String baseUrl, Duration connect, Duration read) {
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connect)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(read);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    public String baseUrl() {
        return baseUrl;
    }

    /**
     * requestId 는 게임 서버가 만들어 X-Request-Id 로 넘긴다 (recommend-api 의 RequestIdFilter 가 그대로 이어 쓴다).
     * → 추천 서버가 타임아웃으로 응답을 못 줘도 이쪽 로그와 저쪽 로그를 같은 id 로 찾을 수 있다.
     */
    public RecCall<RecommendationResponse> recommendations(long userId, String slot, int size) {
        String requestId = newRequestId();
        return call(requestId, () -> client.get()
                .uri(u -> u.path("/v1/recommendations").queryParam("userId", userId)
                        .queryParam("slot", slot).queryParam("size", size).build())
                .header(REQUEST_ID_HEADER, requestId)
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(RecommendationResponse.class));
    }

    public RecCall<SimilarItemsResponse> similar(long itemId, int size) {
        String requestId = newRequestId();
        return call(requestId, () -> client.get()
                .uri(u -> u.path("/v1/items/{id}/similar").queryParam("size", size).build(itemId))
                .header(REQUEST_ID_HEADER, requestId)
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(SimilarItemsResponse.class));
    }

    /** POST /v1/events. body 는 recommend-api EventRequest 필드 이름을 따른다. 백그라운드 스레드에서만 부른다. */
    /** recommend-api POST /v1/events/batch 응답: 받은 건수 + 거절된 건(index, code) */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record BatchResult(int accepted, java.util.List<Rejected> rejected) {
        @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
        public record Rejected(int index, String code, String message) {}
    }

    /** 배치 전송. 이 엔드포인트가 없는 (구버전) recommend-api 면 HTTP_4XX + error 에 "404" → 보내는 쪽이 단건 모드로 전환한다 */
    public RecCall<BatchResult> postEventBatch(java.util.List<Map<String, Object>> events) {
        return call(null, () -> eventClient.post().uri("/v1/events/batch").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("events", events)).retrieve().body(BatchResult.class));
    }

    public RecCall<Void> postEvent(Map<String, Object> body) {
        return call(null, () -> {
            eventClient.post().uri("/v1/events").contentType(MediaType.APPLICATION_JSON).body(body)
                    .retrieve().toBodilessEntity();
            return null;
        });
    }

    private <T> RecCall<T> call(String requestId, Supplier<T> s) {
        long t0 = System.nanoTime();
        try {
            T body = s.get();
            return new RecCall<>(body, RecCall.Outcome.OK, null, elapsed(t0), requestId);
        } catch (Exception e) {
            RecCall.Outcome outcome = classify(e);
            log.debug("recommend-api 호출 실패 {} : {}", outcome, e.toString());
            return new RecCall<>(null, outcome, e.getClass().getSimpleName() + ": " + e.getMessage(), elapsed(t0), requestId);
        }
    }

    static RecCall.Outcome classify(Throwable e) {
        if (e instanceof HttpServerErrorException) return RecCall.Outcome.HTTP_5XX;
        if (e instanceof HttpClientErrorException) return RecCall.Outcome.HTTP_4XX;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof SocketTimeoutException) return RecCall.Outcome.TIMEOUT;
            if (t instanceof ConnectException) return RecCall.Outcome.CONNECTION_REFUSED;
        }
        return RecCall.Outcome.ERROR;
    }

    private static long elapsed(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }

    static String newRequestId() {
        return "shop-" + UUID.randomUUID().toString().replace("-", "");
    }
}

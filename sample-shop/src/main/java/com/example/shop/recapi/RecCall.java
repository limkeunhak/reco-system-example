package com.example.shop.recapi;

/**
 * recommend-api 호출 결과. 예외를 던지지 않고 "결과 + 실패 유형" 으로 돌려준다
 * → 호출하는 쪽(ShopService)이 실패 유형별로 화면을 결정하기 쉽고, 실패가 화면 전체를 깨뜨리지 않는다.
 */
public record RecCall<T>(T body, Outcome outcome, String error, long latencyMs, String requestId) {

    public enum Outcome {
        OK,
        /** 연결은 됐지만 read-timeout 안에 응답이 오지 않음 (또는 connect-timeout) */
        TIMEOUT,
        /** 서버가 떠 있지 않음 (포트 닫힘) */
        CONNECTION_REFUSED,
        /** 추천 서버 내부 오류 (5xx) */
        HTTP_5XX,
        /** 잘못된 요청 (4xx) — 보통 이쪽 버그 */
        HTTP_4XX,
        /** 응답 파싱 실패 등 */
        ERROR
    }

    public boolean ok() {
        return outcome == Outcome.OK && body != null;
    }
}

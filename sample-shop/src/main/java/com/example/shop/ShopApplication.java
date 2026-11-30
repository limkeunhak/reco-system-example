package com.example.shop;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 샘플 게임 상점 = "게임 서버(BFF)" + 웹 상점 화면.
 *
 * <pre>
 *  브라우저(게임 클라이언트 역할) ──▶ sample-shop (게임 서버, 8070) ──▶ recommend-api (8080)
 *                                      · 로그인/유저 상태(재화, 보유)        · 추천, 연관 상품
 *                                      · 2차 fallback (기본 진열)           · 이벤트 수집 POST /v1/events
 *                                      · 이벤트 중복 제거·배치·비동기 전달
 * </pre>
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class ShopApplication {
    public static void main(String[] args) {
        SpringApplication.run(ShopApplication.class, args);
    }
}

package com.example.recsys.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling // 모델 버전 폴링, 상품 마스터 갱신
public class RecommendApiApplication {
    public static void main(String[] args) {
        SpringApplication.run(RecommendApiApplication.class, args);
    }
}

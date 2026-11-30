package com.example.shop.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@ConfigurationProperties("shop")
public record ShopProperties(
        @DefaultValue RecommendApi recommendApi,
        @DefaultValue CatalogSource catalog,
        Map<String, List<Long>> defaultDisplay,
        @DefaultValue("10") int displaySize,
        @DefaultValue Events events,
        @DefaultValue Simulator simulator) {

    public ShopProperties {
        defaultDisplay = defaultDisplay == null ? Map.of() : Map.copyOf(defaultDisplay);
    }

    public record RecommendApi(@DefaultValue("http://localhost:8080") String baseUrl,
                               @DefaultValue("200ms") Duration connectTimeout,
                               @DefaultValue("300ms") Duration readTimeout,
                               @DefaultValue("1s") Duration eventTimeout) {}

    public record CatalogSource(@DefaultValue("") String file, @DefaultValue("30s") Duration reloadInterval) {}

    public record Events(@DefaultValue("true") boolean forwardEnabled,
                         @DefaultValue("50") int batchSize,
                         @DefaultValue("1s") Duration flushInterval,
                         @DefaultValue("10000") int queueCapacity,
                         @DefaultValue("true") boolean includePosition,
                         @DefaultValue("") String localLog,
                         @DefaultValue("true") boolean useBatchApi) {}

    public record Simulator(@DefaultValue("") String historyDir,
                            @DefaultValue("2000") int maxUsers) {}
}

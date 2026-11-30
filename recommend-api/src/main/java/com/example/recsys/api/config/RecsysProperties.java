package com.example.recsys.api.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@ConfigurationProperties(prefix = "recsys")
public record RecsysProperties(
        Model model,
        Catalog catalog,
        Cache cache,
        int maxSize,
        Experiment experiment,
        Map<String, SlotPolicy> slots,
        Events events,
        Chaos chaos,
        AdminConsole adminConsole,
        ModelServer modelServer,
        Redis redis) {

    public record Model(long refreshIntervalMs) {}

    public record Catalog(long refreshIntervalMs) {}

    public record Cache(long candidatesMaxSize, Duration candidatesTtl, Duration ownedTtl) {}

    /** userId 해시 버킷(0~99) 구간별로 그룹/알고리즘을 정한다. */
    public record Experiment(String name, String salt, List<Group> groups) {
        public record Group(String name, String algorithm, int bucketFrom, int bucketTo) {}
    }

    /** 노출 지면(slot)별 정책: 허용 카테고리(비면 전체), 카테고리당 최대 개수(다양성). */
    public record SlotPolicy(List<String> allowedCategories, int maxPerCategory) {
        public boolean allows(String category) {
            return allowedCategories == null || allowedCategories.isEmpty() || allowedCategories.contains(category);
        }
    }

    public record Events(String dir) {}

    public record Chaos(boolean enabled) {}

    /** 운영 콘솔(admin-console) 의 서빙 설정을 폴링한다. 꺼져 있거나 응답이 없으면 위 slots/experiment 기본값 사용. */
    public record AdminConsole(boolean enabled, String baseUrl, long refreshIntervalMs, long timeoutMs) {}

    /** 실시간 재랭킹 모델 서버(Python FastAPI). timeoutMs 를 넘기면 배치 결과 그대로 응답한다. */
    public record ModelServer(boolean enabled, String baseUrl, long timeoutMs, int maxCandidates) {}

    /**
     * Redis. enabled=false 면 같은 기능을 프로세스 메모리로 대신한다 (서버 1대일 때만 의미가 같다).
     * embedded=true 면 앱이 내장 Redis 를 직접 띄운다 (로컬 학습용).
     */
    public record Redis(boolean enabled, boolean embedded, int recentSize, Duration recentTtl, Duration l2Ttl) {}
}

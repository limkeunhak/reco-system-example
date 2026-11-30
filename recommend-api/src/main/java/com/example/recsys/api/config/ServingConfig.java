package com.example.recsys.api.config;

import com.example.recsys.api.config.RecsysProperties.SlotPolicy;

import java.time.LocalDateTime;
import java.util.List;

/**
 * admin-console 의 GET /internal/serving-config 응답 계약.
 * admin-console(Kotlin) 의 internal/ServingConfig.kt 와 필드가 같아야 한다.
 */
public final class ServingConfig {
    private ServingConfig() {}

    public static final String STRATEGY_EXPERIMENT = "EXPERIMENT";

    public record Document(String configVersion, LocalDateTime generatedAt, List<Slot> slots,
                           List<Campaign> campaigns, Experiment experiment) {}

    /** strategy: EXPERIMENT = 실험 배정을 따름, 그 외(popularity/item_cf/bpr_mf) = 이 슬롯은 고정 알고리즘 */
    public record Slot(String slotId, String displayName, int defaultSize, int maxPerCategory, List<String> allowedCategories,
                       String strategy, boolean rerankEnabled, int frequencyCap, boolean enabled) {
        public SlotPolicy policy() {
            return new SlotPolicy(allowedCategories == null ? List.of() : allowedCategories, maxPerCategory);
        }
    }

    public record Campaign(long campaignId, String name, String slotId, LocalDateTime startAt, LocalDateTime endAt, int priority,
                           Integer targetMinLevel, Integer targetMaxLevel, List<String> targetPayTiers, List<CampaignItem> items) {}

    /** action: PIN | BOOST | BLOCK */
    public record CampaignItem(long itemId, String action, Integer pinPosition, Double boostFactor) {}

    public record Experiment(String name, String salt, List<Group> groups) {
        public record Group(String name, String algorithm, int bucketFrom, int bucketTo) {}
    }
}

package com.example.recsys.api.service;

import com.example.recsys.api.config.RecsysProperties.SlotPolicy;
import com.example.recsys.api.config.ServingConfig.Campaign;
import com.example.recsys.api.config.ServingConfig.CampaignItem;
import com.example.recsys.api.domain.Item;
import com.example.recsys.api.domain.RecommendedItem;
import com.example.recsys.api.domain.ScoredItem;
import com.example.recsys.api.domain.UserProfile;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class CampaignRulesTest {

    private final LocalDateTime now = LocalDateTime.of(2026, 12, 1, 12, 0);
    private final SlotPolicy all = new SlotPolicy(List.of(), 0);
    private final Map<Long, Item> catalog = new HashMap<>();

    CampaignRulesTest() {
        for (long i = 1; i <= 9; i++) catalog.put(i, new Item(i, "i" + i, i <= 5 ? "COSTUME" : "CONSUMABLE", 100, i != 9, i <= 5));
    }

    private Campaign campaign(long id, int priority, String slot, List<CampaignItem> items) {
        return new Campaign(id, "c" + id, slot, now.minusDays(1), now.plusDays(1), priority, null, null, List.of(), items);
    }

    private static CampaignItem pin(long item, int pos) { return new CampaignItem(item, "PIN", pos, null); }
    private static CampaignItem boost(long item, double f) { return new CampaignItem(item, "BOOST", null, f); }
    private static CampaignItem block(long item) { return new CampaignItem(item, "BLOCK", null, null); }

    private static List<RecommendedItem> recs(long... ids) {
        return java.util.Arrays.stream(ids).mapToObj(i -> new RecommendedItem(i, "i" + i, "COSTUME", 100, 1.0, "item_cf")).toList();
    }

    @Test
    void planFiltersBySlotPeriodAndTarget() {
        var expired = new Campaign(9, "old", null, now.minusDays(3), now.minusDays(1), 0, null, null, List.of(), List.of(pin(1, 1)));
        var otherSlot = campaign(2, 0, "event_tab", List.of(pin(2, 1)));
        var whaleOnly = new Campaign(3, "whale", null, now.minusDays(1), now.plusDays(1), 0, 50, null, List.of("WHALE"), List.of(pin(3, 1)));
        var campaigns = List.of(expired, otherSlot, whaleOnly);

        assertThat(CampaignRules.plan(campaigns, "shop_main", new UserProfile(1, 80, "WHALE"), now).matchedCampaigns()).containsExactly(3L);
        assertThat(CampaignRules.plan(campaigns, "shop_main", new UserProfile(1, 80, "LOW"), now).matchedCampaigns()).isEmpty();
        assertThat(CampaignRules.plan(campaigns, "shop_main", new UserProfile(1, 10, "WHALE"), now).matchedCampaigns()).isEmpty();
        // 유저 정보를 모르면 대상 조건 있는 캠페인은 적용하지 않는다
        assertThat(CampaignRules.plan(campaigns, "shop_main", null, now).matchedCampaigns()).isEmpty();
        // 종료 시각은 포함하지 않는다 [start, end)
        assertThat(CampaignRules.plan(List.of(whaleOnly), "shop_main", new UserProfile(1, 80, "WHALE"), now.plusDays(1)).pins()).isEmpty();
    }

    @Test
    void conflictRules() {
        var low = campaign(1, 1, null, List.of(pin(1, 1), boost(6, 1.5), pin(7, 2)));
        var high = campaign(2, 9, null, List.of(pin(2, 1), boost(6, 3.0), block(7)));
        var plan = CampaignRules.plan(List.of(low, high), "shop_main", null, now);
        assertThat(plan.pins()).extracting(CampaignRules.Pin::itemId).containsExactly(2L); // 위치 1은 priority 9 가 이김, 7 은 BLOCK 이 이김
        assertThat(plan.boosts()).containsEntry(6L, 3.0);                                   // 배수는 곱하지 않고 최대값
        assertThat(plan.blocked()).containsExactly(7L);
    }

    @Test
    void boostReordersCandidates() {
        var plan = CampaignRules.plan(List.of(campaign(1, 0, null, List.of(boost(3, 5.0)))), "s", null, now);
        var out = CampaignRules.applyBoosts(List.of(new ScoredItem(1, 1.0), new ScoredItem(2, 0.8), new ScoredItem(3, 0.3)), plan);
        assertThat(out).extracting(ScoredItem::itemId).containsExactly(3L, 1L, 2L);
    }

    /** 4단계 리뷰 #3 회귀: BPR 원시 점수처럼 음수인 후보도 부스트하면 올라가야 한다 (예전엔 -0.3 × 1.5 = -0.45 로 내려갔다) */
    @Test
    void boostNeverLowersRankEvenWithNegativeScores() {
        var cands = List.of(new ScoredItem(1, -0.1), new ScoredItem(2, -0.3), new ScoredItem(3, -0.4));
        // 순위 점수 [1, 1/2, 1/3]. 배수 1.4 → 0.7: 오르지만 1위는 못 넘는다 (예전 원시 곱이면 -0.42 로 "내려갔다")
        var small = CampaignRules.plan(List.of(campaign(1, 0, null, List.of(boost(2, 1.4)))), "s", null, now);
        assertThat(CampaignRules.applyBoosts(cands, small)).extracting(ScoredItem::itemId).containsExactly(1L, 2L, 3L);
        var big = CampaignRules.plan(List.of(campaign(1, 0, null, List.of(boost(2, 4.0)))), "s", null, now);
        assertThat(CampaignRules.applyBoosts(cands, big)).extracting(ScoredItem::itemId).containsExactly(2L, 1L, 3L);
        // 최하위(3위)도 배수가 순위보다 크면 맨 위로 (1/3 × 3.5 = 1.17 > 1.0)
        var last = CampaignRules.plan(List.of(campaign(1, 0, null, List.of(boost(3, 3.5)))), "s", null, now);
        assertThat(CampaignRules.applyBoosts(cands, last).get(0).itemId()).isEqualTo(3L);
        // 점수가 전부 같아도 NaN 없이 동작
        var flat = List.of(new ScoredItem(1, 0.0), new ScoredItem(2, 0.0));
        assertThat(CampaignRules.applyBoosts(flat, small)).extracting(ScoredItem::itemId).containsExactly(2L, 1L);
    }

    /**
     * 5단계 회귀 (최종 E2E 에서 발견): ×1.5 부스트가 9위를 1위로 올리면 안 된다 (4단계 [0.5,1] 정규화의 과한 효과).
     * 실제 E2E 의 bpr_mf 점수 분포(3.34 … 1.64)를 그대로 썼다.
     */
    @Test
    void modestBoostMovesItemModestly() {
        double[] scores = {3.3383, 3.2563, 2.9679, 2.7832, 2.3873, 2.3395, 2.2565, 2.1404, 1.7151, 1.6394};
        List<ScoredItem> cands = new java.util.ArrayList<>();
        for (int i = 0; i < scores.length; i++) cands.add(new ScoredItem(100 + i, scores[i]));
        var plan = CampaignRules.plan(List.of(campaign(1, 0, null, List.of(boost(108, 1.5)))), "s", null, now); // 9위
        int pos = CampaignRules.applyBoosts(cands, plan).stream().map(ScoredItem::itemId).toList().indexOf(108L) + 1;
        assertThat(pos).isBetween(5, 7); // 원시 점수 곱(2.57 → 5위)과 비슷한 정도. 4단계 방식은 1위였다
        // 동점은 같은 순위 → 같은 점수, 부스트 받은 쪽이 앞으로
        var tie = List.of(new ScoredItem(1, 0.5), new ScoredItem(2, 0.5));
        assertThat(CampaignRules.applyBoosts(tie, CampaignRules.plan(List.of(campaign(1, 0, null, List.of(boost(2, 1.1)))), "s", null, now)))
                .extracting(ScoredItem::itemId).containsExactly(2L, 1L);
    }

    @Test
    void pinsInsertAtPositionDedupAndKeepSize() {
        var plan = CampaignRules.plan(List.of(campaign(1, 0, null, List.of(pin(6, 1), pin(3, 3)))), "s", null, now);
        var out = CampaignRules.applyPins(recs(1, 2, 3, 4), plan, catalog, Set.of(), all, 4);
        assertThat(out).extracting(RecommendedItem::itemId).containsExactly(6L, 1L, 3L, 2L); // 3 은 원래 자리에서 빠지고 3번째로
        assertThat(out.get(0).source()).isEqualTo("campaign_pin");
    }

    @Test
    void pinsRespectSafetyRules() {
        var plan = CampaignRules.plan(List.of(campaign(1, 0, null, List.of(pin(9, 1), pin(4, 2), pin(6, 3)))), "s", null, now);
        // 9 = 판매중지, 4 = 보유한 1회성, 6 = 지면 정책상 허용 안 되는 카테고리
        var out = CampaignRules.applyPins(recs(1, 2), plan, catalog, Set.of(4L), new SlotPolicy(List.of("COSTUME"), 0), 3);
        assertThat(out).extracting(RecommendedItem::itemId).containsExactly(1L, 2L);
    }

    @Test
    void pinBeyondListEndIsAppended() {
        var plan = CampaignRules.plan(List.of(campaign(1, 0, null, List.of(pin(7, 10)))), "s", null, now);
        assertThat(CampaignRules.applyPins(recs(1, 2), plan, catalog, Set.of(), all, 5))
                .extracting(RecommendedItem::itemId).containsExactly(1L, 2L, 7L);
    }
}

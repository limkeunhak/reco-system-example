package com.example.recsys.api.service;

import com.example.recsys.api.config.RecsysProperties.SlotPolicy;
import com.example.recsys.api.config.ServingConfig.Campaign;
import com.example.recsys.api.config.ServingConfig.CampaignItem;
import com.example.recsys.api.domain.Item;
import com.example.recsys.api.domain.RecommendedItem;
import com.example.recsys.api.domain.ScoredItem;
import com.example.recsys.api.domain.UserProfile;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 운영 캠페인을 추천 결과에 적용한다. 스프링 의존 없는 순수 함수 (단위 테스트 대상).
 *
 * <pre>
 *  ① plan:  이 요청(슬롯, 시각, 유저 상태)에 해당하는 캠페인을 고르고 → 제외 목록 / 부스트 배수 / 고정 위치 로 정리
 *  ② boost: 후보 점수 × 배수 후 다시 정렬 (필터·다양성 전에)
 *  ③ block: 후처리(CandidatePostProcessor)의 exclude 로 넘겨 후보와 fallback 모두에서 제외
 *  ④ pin:   최종 목록의 지정 위치에 끼워 넣기 (다양성 제한 무시, 단 판매중지/보유/제외/지면정책은 지킨다)
 * </pre>
 *
 * 충돌 규칙 (운영자에게 문서로 알려줘야 하는 부분):
 *  - 같은 위치 PIN 이 여럿이면 priority 높은 캠페인이 이긴다 (같으면 campaignId 작은 쪽)
 *  - 같은 상품에 BLOCK 과 PIN/BOOST 가 같이 걸리면 BLOCK 이 이긴다 (보여주면 안 되는 쪽이 안전)
 *  - 같은 상품에 BOOST 가 여럿이면 가장 큰 배수 하나만 (곱하면 의도보다 커진다)
 *
 * A/B 실험과의 관계: 캠페인은 control/treatment 모두에 똑같이 적용된다. 그래야 실험 결과가 "알고리즘 차이" 로만 남는다.
 */
public final class CampaignRules {

    private CampaignRules() {}

    public record Pin(int position, long itemId, long campaignId) {}

    public record Plan(Set<Long> blocked, Map<Long, Double> boosts, List<Pin> pins, List<Long> matchedCampaigns) {
        public static final Plan EMPTY = new Plan(Set.of(), Map.of(), List.of(), List.of());
    }

    public static Plan plan(List<Campaign> campaigns, String slotId, UserProfile profile, LocalDateTime now) {
        List<Campaign> matched = campaigns.stream()
                .filter(c -> c.slotId() == null || c.slotId().equals(slotId))
                .filter(c -> !now.isBefore(c.startAt()) && now.isBefore(c.endAt()))   // [start, end)
                .filter(c -> targets(c, profile))
                .sorted(Comparator.comparingInt(Campaign::priority).reversed().thenComparingLong(Campaign::campaignId))
                .toList();
        if (matched.isEmpty()) return Plan.EMPTY;

        Set<Long> blocked = new HashSet<>();
        Map<Long, Double> boosts = new HashMap<>();
        TreeMap<Integer, Pin> pinsByPos = new TreeMap<>();
        Set<Long> pinnedItems = new HashSet<>();
        for (Campaign c : matched) {
            for (CampaignItem i : c.items()) if ("BLOCK".equals(i.action())) blocked.add(i.itemId());
        }
        for (Campaign c : matched) {   // priority 높은 순서
            for (CampaignItem i : c.items()) {
                if (blocked.contains(i.itemId())) continue;
                if ("BOOST".equals(i.action()) && i.boostFactor() != null) boosts.merge(i.itemId(), i.boostFactor(), Math::max);
                if ("PIN".equals(i.action()) && i.pinPosition() != null
                        && !pinsByPos.containsKey(i.pinPosition()) && pinnedItems.add(i.itemId())) {
                    pinsByPos.put(i.pinPosition(), new Pin(i.pinPosition(), i.itemId(), c.campaignId()));
                }
            }
        }
        return new Plan(Set.copyOf(blocked), Map.copyOf(boosts), List.copyOf(pinsByPos.values()),
                matched.stream().map(Campaign::campaignId).toList());
    }

    /**
     * 대상 조건. 조건이 있는 캠페인인데 유저 정보를 모르면(조회 실패, 신규 유저) 적용하지 않는다.
     * "결제 등급 WHALE 전용 패키지" 를 모르는 유저에게 잘못 보여주는 것보다 안 보여주는 쪽이 안전하다.
     */
    static boolean targets(Campaign c, UserProfile p) {
        boolean hasCondition = c.targetMinLevel() != null || c.targetMaxLevel() != null
                || (c.targetPayTiers() != null && !c.targetPayTiers().isEmpty());
        if (!hasCondition) return true;
        if (p == null) return false;
        if (c.targetMinLevel() != null && p.level() < c.targetMinLevel()) return false;
        if (c.targetMaxLevel() != null && p.level() > c.targetMaxLevel()) return false;
        return c.targetPayTiers() == null || c.targetPayTiers().isEmpty() || c.targetPayTiers().contains(p.payTier());
    }

    /**
     * 부스트 적용 후 점수 내림차순 재정렬.
     *
     * <p>점수 = (1 / 순위) × 배수. 순위는 후보 안 점수 내림차순이고, 같은 점수는 같은 순위다.
     * 원시 점수에 그대로 곱하지 않는 이유 (4단계 리뷰 #3): BPR 점수(b_i + p·q)는 음수·0 이 나올 수 있어
     * -0.3 × 1.5 = -0.45 처럼 "부스트했더니 내려가는" 역효과가 난다. 알고리즘마다 점수 크기도 다르다(인기도 수백, CF 몇 점).
     *
     * <p>왜 min-max 정규화가 아니라 역순위인가 (5단계 최종 E2E 에서 바꿈): 4단계에서는 [0.5, 1] 로 정규화한 뒤 곱했는데,
     * 범위가 좁아 ×1.5 만으로 9위 상품이 1위가 됐다 (원시 점수로는 5위 근처). 운영자가 기대하는 "1.5배" 보다 훨씬 셌다.
     * 바닥을 낮추면 반대로 최하위가 아무리 부스트해도 안 움직인다. 역순위는 음수에 안전하고, 크기와 무관하며,
     * "×2 = 2위였다면 1위와 같은 점수" 처럼 배수의 의미가 순위로 설명된다 (×1.5 면 9위 → 6위 근처).
     * 부스트가 걸린 응답의 score 는 원시 점수가 아니라 이 순위 점수다.
     */
    public static List<ScoredItem> applyBoosts(List<ScoredItem> candidates, Plan plan) {
        if (plan.boosts().isEmpty() || candidates.isEmpty()) return candidates;
        List<ScoredItem> byScore = new ArrayList<>(candidates);
        byScore.sort(Comparator.comparingDouble(ScoredItem::score).reversed()); // 안정 정렬
        List<ScoredItem> out = new ArrayList<>(byScore.size());
        int rank = 0;
        for (int i = 0; i < byScore.size(); i++) {
            ScoredItem s = byScore.get(i);
            if (i == 0 || Double.compare(s.score(), byScore.get(i - 1).score()) != 0) rank = i + 1; // 동점은 같은 순위
            out.add(new ScoredItem(s.itemId(), (1.0 / rank) * plan.boosts().getOrDefault(s.itemId(), 1.0)));
        }
        out.sort(Comparator.comparingDouble(ScoredItem::score).reversed());
        return out;
    }

    /**
     * 고정 노출. 지정 위치(1부터)에 끼워 넣고, 이미 목록에 있던 같은 상품은 원래 자리에서 뺀 뒤, size 로 자른다.
     * 고정 상품도 "보여주면 안 되는 상품" 규칙은 지킨다: 판매중지, 이미 보유한 1회성, 제외 목록, 지면 허용 카테고리.
     */
    public static List<RecommendedItem> applyPins(List<RecommendedItem> items, Plan plan, Map<Long, Item> catalog,
                                                  Set<Long> owned, SlotPolicy policy, int size) {
        if (plan.pins().isEmpty()) return items;
        List<RecommendedItem> out = new ArrayList<>(items);
        LinkedHashSet<Long> pinned = new LinkedHashSet<>();
        for (Pin p : plan.pins()) {
            Item item = catalog.get(p.itemId());
            if (item == null || !item.onSale() || (item.oneTime() && owned.contains(item.itemId()))
                    || plan.blocked().contains(item.itemId()) || !policy.allows(item.category())) continue;
            double score = out.stream().filter(r -> r.itemId() == p.itemId()).mapToDouble(RecommendedItem::score).findFirst().orElse(0.0);
            out.removeIf(r -> r.itemId() == p.itemId());
            out.add(Math.min(p.position() - 1, out.size()), RecommendedItem.of(item, score, "campaign_pin"));
            pinned.add(item.itemId());
        }
        // 잘라낼 때 고정 상품이 밀려나지 않도록: 고정 상품이 아닌 것부터 뒤에서 뺀다
        while (out.size() > size) {
            int idx = out.size() - 1;
            while (idx >= 0 && pinned.contains(out.get(idx).itemId())) idx--;
            if (idx < 0) break;
            out.remove(idx);
        }
        return out.size() > size ? out.subList(0, size) : out;
    }
}

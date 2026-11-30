package com.example.recsys.api.service;

import com.example.recsys.api.config.RecsysProperties.SlotPolicy;
import com.example.recsys.api.domain.Item;
import com.example.recsys.api.domain.RecommendedItem;
import com.example.recsys.api.domain.ScoredItem;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 후보 → 최종 목록 변환. 스프링 의존이 없는 순수 함수라 단위 테스트하기 쉽다.
 *
 * <pre>
 *  ① 비즈니스 필터: 마스터에 없음 / 판매중지 / 이미 보유한 1회성 상품 / 지면 노출 정책(허용 카테고리) / 제외 목록
 *  ② 다양성 재정렬: 개인화 후보를 점수 순으로 고르되 카테고리당 maxPerCategory 개까지만 (편중 완화)
 *  ③ 그래도 부족하면 카테고리 제한을 풀고 "남은 개인화 후보" 로 채운다
 *  ④ 그래도 부족할 때만 인기 목록으로 채운다 (fallback) — 제한 지킴 → 제한 해제 순서
 * </pre>
 *
 * 정책 결정 (1단계 리뷰 #2): 예전에는 ② 다음에 인기 목록을 먼저 넣었다. 그러면 개인화 후보가 충분한데도 선호 카테고리가
 * 2~3개에 몰린 유저는 인기 상품이 섞이고 fallback=true(INSUFFICIENT_CANDIDATES) 로 집계됐다.
 *  - 장애 감시용 fallback 비율 지표가 "다양성 때문에" 오염되고
 *  - A/B 실험군(item_cf)에 인기도 추천이 섞여 알고리즘 비교가 흐려졌다.
 * 그래서 "개인화 결과를 다 쓴 뒤에도 모자랄 때만 fallback" 으로 바꿨다. 대가로, 후보가 한 카테고리에 몰린 유저는
 * 다양성 상한이 지켜지지 않을 수 있다(다양성 < 개인화). 다양성을 더 원하면 배치 후보 단계에서 카테고리를 섞어 뽑아야 한다.
 *
 * 왜 서빙 시점에 다시 필터링하나? 후보는 배치(하루 1번 등)에 만들어지는데, 판매 상태·보유 여부는 그 사이에 바뀐다.
 * "배치는 넉넉히(50개) 뽑고, 서빙에서 최신 상태로 거른다" 가 기본 패턴이다.
 */
public final class CandidatePostProcessor {

    public record Result(List<RecommendedItem> items, int fromPrimary, int fromFallback, Map<String, Integer> filtered) {}

    private CandidatePostProcessor() {}

    public static Result process(List<ScoredItem> primary, String primarySource,
                                 List<ScoredItem> fallback, String fallbackSource,
                                 Map<Long, Item> catalog, Set<Long> owned, Set<Long> exclude,
                                 SlotPolicy policy, int size) {
        Map<String, Integer> filtered = new LinkedHashMap<>();
        List<Pick> p = filter(primary, primarySource, catalog, owned, exclude, policy, filtered);
        List<Pick> f = filter(fallback, fallbackSource, catalog, owned, exclude, policy, null); // fallback 필터 집계는 생략

        int cap = policy.maxPerCategory() <= 0 ? size : policy.maxPerCategory();
        LinkedHashSet<Long> chosenIds = new LinkedHashSet<>();
        List<Pick> chosen = new ArrayList<>();
        Map<String, Integer> perCategory = new HashMap<>();

        // ② 카테고리 제한을 지키며 개인화 후보
        take(p, cap, size, chosen, chosenIds, perCategory);
        // ③ 제한을 풀고 남은 개인화 후보
        take(p, Integer.MAX_VALUE, size, chosen, chosenIds, perCategory);
        // ④ 그래도 모자라면 인기 목록 (제한 지킴 → 해제)
        take(f, cap, size, chosen, chosenIds, perCategory);
        take(f, Integer.MAX_VALUE, size, chosen, chosenIds, perCategory);

        // 최종 순서: 고른 순서 그대로 (점수 순 + 다양성 반영)
        List<RecommendedItem> out = new ArrayList<>();
        int fromPrimary = 0;
        for (Pick pk : chosen) {
            out.add(RecommendedItem.of(pk.item, pk.score, pk.source));
            if (pk.source.equals(primarySource)) fromPrimary++;
        }
        return new Result(out, fromPrimary, out.size() - fromPrimary, filtered);
    }

    private record Pick(Item item, double score, String source) {}

    private static List<Pick> filter(List<ScoredItem> list, String source, Map<Long, Item> catalog, Set<Long> owned,
                                     Set<Long> exclude, SlotPolicy policy, Map<String, Integer> counter) {
        List<Pick> out = new ArrayList<>();
        for (ScoredItem s : list) {
            Item item = catalog.get(s.itemId());
            String reason = null;
            if (item == null) reason = "unknown_item";
            else if (!item.onSale()) reason = "not_on_sale";
            else if (item.oneTime() && owned.contains(item.itemId())) reason = "already_owned";
            else if (!policy.allows(item.category())) reason = "slot_policy";
            else if (exclude.contains(item.itemId())) reason = "excluded";
            if (reason != null) {
                if (counter != null) counter.merge(reason, 1, Integer::sum);
                continue;
            }
            out.add(new Pick(item, s.score(), source));
        }
        return out;
    }

    private static void take(List<Pick> from, int cap, int size, List<Pick> chosen, Set<Long> chosenIds, Map<String, Integer> perCategory) {
        for (Pick pk : from) {
            if (chosen.size() >= size) return;
            if (chosenIds.contains(pk.item.itemId())) continue;
            if (perCategory.getOrDefault(pk.item.category(), 0) >= cap) continue;
            chosen.add(pk);
            chosenIds.add(pk.item.itemId());
            perCategory.merge(pk.item.category(), 1, Integer::sum);
        }
    }
}

package com.example.recsys.api.service;

import com.example.recsys.api.config.RecsysProperties.SlotPolicy;
import com.example.recsys.api.domain.Item;
import com.example.recsys.api.domain.RecommendedItem;
import com.example.recsys.api.domain.ScoredItem;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class CandidatePostProcessorTest {

    private final Map<Long, Item> catalog = new HashMap<>();
    private final SlotPolicy all = new SlotPolicy(List.of(), 0);

    CandidatePostProcessorTest() {
        // 1~5 코스튬(1회성), 6~8 소모품, 9 판매중지
        for (long i = 1; i <= 5; i++) catalog.put(i, new Item(i, "c" + i, "COSTUME", 1000, true, true));
        for (long i = 6; i <= 8; i++) catalog.put(i, new Item(i, "p" + i, "CONSUMABLE", 100, true, false));
        catalog.put(9L, new Item(9, "x", "COSTUME", 1000, false, false));
    }

    private static List<ScoredItem> scored(long... ids) {
        return java.util.Arrays.stream(ids).mapToObj(id -> new ScoredItem(id, 100 - id)).toList();
    }

    private static List<Long> ids(CandidatePostProcessor.Result r) {
        return r.items().stream().map(RecommendedItem::itemId).toList();
    }

    @Test
    void filtersNotOnSaleOwnedOneTimeAndUnknown() {
        var r = CandidatePostProcessor.process(scored(9, 1, 2, 404, 6), "cf", List.of(), "pop",
                catalog, Set.of(1L, 6L), Set.of(), all, 10);
        // 9 판매중지, 1 보유(1회성), 404 미존재 → 제외. 6 은 보유했지만 반복구매 상품이라 유지
        assertThat(ids(r)).containsExactly(2L, 6L);
        assertThat(r.filtered()).containsEntry("not_on_sale", 1).containsEntry("already_owned", 1).containsEntry("unknown_item", 1);
    }

    @Test
    void fillsShortageFromFallbackWithoutDuplicates() {
        var r = CandidatePostProcessor.process(scored(2), "cf", scored(2, 7, 8), "pop",
                catalog, Set.of(), Set.of(), all, 3);
        assertThat(ids(r)).containsExactly(2L, 7L, 8L);
        assertThat(r.fromPrimary()).isEqualTo(1);
        assertThat(r.fromFallback()).isEqualTo(2);
        assertThat(r.items().get(1).source()).isEqualTo("pop");
    }

    @Test
    void diversityCapsCategoryThenRelaxesIfNeeded() {
        SlotPolicy cap2 = new SlotPolicy(List.of(), 2);
        // 코스튬 1~5 가 점수 상위지만 카테고리당 2개 → 소모품이 끼어든다
        var r = CandidatePostProcessor.process(scored(1, 2, 3, 4, 6, 7), "cf", List.of(), "pop",
                catalog, Set.of(), Set.of(), cap2, 4);
        assertThat(ids(r)).containsExactly(1L, 2L, 6L, 7L);
        // 다른 카테고리 후보가 없으면 제한을 풀고 채운다 (빈 칸보다 낫다)
        var r2 = CandidatePostProcessor.process(scored(1, 2, 3, 4), "cf", List.of(), "pop",
                catalog, Set.of(), Set.of(), cap2, 4);
        assertThat(ids(r2)).containsExactly(1L, 2L, 3L, 4L);
    }

    /** 리뷰 #2 회귀: 개인화 후보가 충분하면 다양성 때문에 인기 상품을 섞지 않는다 (fallback 으로 집계되지 않음) */
    @Test
    void enoughPersonalizedCandidatesNeverPullFallbackForDiversity() {
        SlotPolicy cap2 = new SlotPolicy(List.of(), 2);
        var r = CandidatePostProcessor.process(scored(1, 2, 3, 4), "cf", scored(6, 7, 8), "pop",
                catalog, Set.of(), Set.of(), cap2, 4);
        assertThat(ids(r)).containsExactly(1L, 2L, 3L, 4L); // 전부 코스튬이지만 개인화 결과 우선
        assertThat(r.fromFallback()).isZero();
        // 개인화 후보가 진짜 모자랄 때만 인기로 채운다
        var r2 = CandidatePostProcessor.process(scored(1, 2), "cf", scored(6, 7, 8), "pop",
                catalog, Set.of(), Set.of(), cap2, 4);
        assertThat(ids(r2)).containsExactly(1L, 2L, 6L, 7L);
        assertThat(r2.fromFallback()).isEqualTo(2);
    }

    @Test
    void slotPolicyRestrictsCategoriesAndExcludeListWorks() {
        SlotPolicy consumableOnly = new SlotPolicy(List.of("CONSUMABLE"), 10);
        var r = CandidatePostProcessor.process(scored(1, 6, 7, 8), "cf", List.of(), "pop",
                catalog, Set.of(), Set.of(7L), consumableOnly, 10);
        assertThat(ids(r)).containsExactly(6L, 8L);
    }

    @Test
    void emptyEverythingReturnsEmpty() {
        var r = CandidatePostProcessor.process(List.of(), "cf", List.of(), "pop", catalog, Set.of(), Set.of(), all, 10);
        assertThat(r.items()).isEmpty();
    }
}

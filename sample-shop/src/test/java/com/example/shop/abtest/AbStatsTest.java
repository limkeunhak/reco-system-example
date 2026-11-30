package com.example.shop.abtest;

import com.example.shop.event.ShopEvent;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class AbStatsTest {

    static List<ShopEvent> events(String group, String slot, int imp, int click, int buy) {
        List<ShopEvent> l = new ArrayList<>();
        add(l, group, slot, "impression", imp);
        add(l, group, slot, "click", click);
        add(l, group, slot, "purchase", buy);
        return l;
    }

    static void add(List<ShopEvent> l, String group, String slot, String type, int n) {
        for (int i = 0; i < n; i++) {
            l.add(new ShopEvent("e", LocalDateTime.now(), 1, i, type, slot, "r", 1, "v", group, "item_cf", group == null, false));
        }
    }

    @Test
    void CTR_은_클릭_나누기_노출_CVR_은_구매_나누기_클릭() {
        List<ShopEvent> es = new ArrayList<>();
        es.addAll(events("control", "shop_main", 1000, 50, 5));
        es.addAll(events("treatment", "shop_main", 1000, 80, 12));

        AbStats.Report r = AbStats.compute(es, e -> true);

        AbStats.Row c = r.byGroup().get(0);
        assertThat(c.key()).isEqualTo("control");
        assertThat(c.ctr()).isCloseTo(0.05, within(1e-9));
        assertThat(c.cvr()).isCloseTo(0.10, within(1e-9));
        AbStats.Row t = r.byGroup().get(1);
        assertThat(t.ctr()).isCloseTo(0.08, within(1e-9));
        assertThat(t.cvr()).isCloseTo(0.15, within(1e-9));
        assertThat(r.controlVsTreatment().ctrLift()).isCloseTo(0.6, within(1e-9));
        assertThat(r.controlVsTreatment().ctrZ()).isGreaterThan(1.96); // 5% vs 8% (n=1000) 는 유의
        assertThat(r.totalEvents()).isEqualTo(2147);
    }

    @Test
    void 분모가_0이면_null_이고_실험군_없는_이벤트는_none_으로_분리() {
        List<ShopEvent> es = new ArrayList<>(events(null, "shop_main", 0, 3, 0));
        es.addAll(events("control", "consumable_shop", 10, 0, 0));

        AbStats.Report r = AbStats.compute(es, e -> true);

        AbStats.Row none = r.byGroup().stream().filter(x -> x.key().equals(AbStats.NONE)).findFirst().orElseThrow();
        assertThat(none.ctr()).isNull();          // 노출 0
        assertThat(none.cvr()).isEqualTo(0.0);
        AbStats.Row control = r.byGroup().stream().filter(x -> x.key().equals("control")).findFirst().orElseThrow();
        assertThat(control.cvr()).isNull();       // 클릭 0
        assertThat(r.controlVsTreatment()).isNull(); // treatment 없음
        assertThat(r.byGroupAndSlot()).extracting(AbStats.Row::key).contains("control / consumable_shop", "(none) / shop_main");
    }

    @Test
    void 필터와_통계_보조함수() {
        List<ShopEvent> es = events("control", "shop_main", 10, 1, 0);
        assertThat(AbStats.compute(es, ShopEvent::simulated).totalEvents()).isZero();
        assertThat(AbStats.ratio(1, 0)).isNull();
        assertThat(AbStats.lift(0.0, 0.1)).isNull();
        assertThat(AbStats.twoProportionZ(5, 100, 5, 100)).isCloseTo(0.0, within(1e-9));
        assertThat(AbStats.twoProportionZ(0, 0, 1, 10)).isNull();
    }

    /** 4단계 리뷰 #6: 실험군이 찍혀 있어도 2차 fallback 이벤트는 (none) — 예전 기록이 control/treatment CTR 에 섞이지 않게 */
    @org.junit.jupiter.api.Test
    void 기본_진열_이벤트는_실험군이_있어도_none() {
        var bff = new com.example.shop.event.ShopEvent("e1", java.time.LocalDateTime.now(), 1, 2, "impression", "shop_main",
                "r", 1, "v1", "treatment", "bff_default", true, false);
        org.assertj.core.api.Assertions.assertThat(AbStats.group(bff)).isEqualTo("(none)");
    }
}

package com.example.shop.abtest;

import com.example.shop.event.ShopEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 실험군별 노출/클릭/구매 집계와 CTR·CVR 계산 (순수 함수, 단위 테스트 대상).
 *
 * CTR = 클릭 / 노출, CVR = 구매 / 클릭 (클릭한 사람 중 산 비율). 분모가 0 이면 null (화면에 "-").
 * 실험군이 없는 이벤트 = 게임 서버 기본 진열(추천 서버 응답 없음)이나 귀속 정보가 없는 이벤트 → "(none)" 으로 따로 센다.
 * 이걸 control/treatment 에 섞으면 추천 서버 장애가 "알고리즘 성능 하락" 처럼 보이게 된다.
 */
public final class AbStats {

    public static final String NONE = "(none)";

    private AbStats() {}

    public record Row(String key, long impressions, long clicks, long purchases, Double ctr, Double cvr) {}

    public record Comparison(String baseline, String variant, Double ctrLift, Double ctrZ) {}

    public record Report(long totalEvents, List<Row> byGroup, List<Row> byGroupAndSlot, List<Row> bySource,
                         Comparison controlVsTreatment) {}

    public static Report compute(List<ShopEvent> events, Predicate<ShopEvent> filter) {
        List<ShopEvent> es = events.stream().filter(filter).toList();
        List<Row> byGroup = aggregate(es, e -> group(e));
        List<Row> byGroupSlot = aggregate(es, e -> group(e) + " / " + (e.slot() == null ? "unknown" : e.slot()));
        List<Row> bySource = aggregate(es, e -> e.source() == null ? "(unknown)" : e.source());
        Row control = byGroup.stream().filter(r -> r.key().equals("control")).findFirst().orElse(null);
        Row treatment = byGroup.stream().filter(r -> r.key().equals("treatment")).findFirst().orElse(null);
        Comparison cmp = (control == null || treatment == null) ? null
                : new Comparison("control", "treatment", lift(control.ctr(), treatment.ctr()),
                twoProportionZ(control.clicks(), control.impressions(), treatment.clicks(), treatment.impressions()));
        return new Report(es.size(), byGroup, byGroupSlot, bySource, cmp);
    }

    /** 2차 fallback(게임 서버 기본 진열) 이벤트는 실험군이 기록돼 있어도 (none) — 예전 기록과의 호환을 위한 이중 방어 (4단계 리뷰 #6) */
    static String group(ShopEvent e) {
        if (e.bffFallback()) return NONE;
        return e.experimentGroup() == null || e.experimentGroup().isBlank() ? NONE : e.experimentGroup();
    }

    public static List<Row> aggregate(List<ShopEvent> events, Function<ShopEvent, String> keyFn) {
        Map<String, long[]> acc = new TreeMap<>();
        for (ShopEvent e : events) {
            long[] c = acc.computeIfAbsent(keyFn.apply(e), k -> new long[3]);
            switch (e.eventType()) {
                case "impression" -> c[0]++;
                case "click" -> c[1]++;
                case "purchase" -> c[2]++;
                default -> { }
            }
        }
        List<Row> rows = new ArrayList<>();
        acc.forEach((k, c) -> rows.add(new Row(k, c[0], c[1], c[2], ratio(c[1], c[0]), ratio(c[2], c[1]))));
        rows.sort(Comparator.comparing(Row::key));
        return rows;
    }

    public static Double ratio(long num, long den) {
        return den == 0 ? null : (double) num / den;
    }

    /** (variant - baseline) / baseline. 예: 0.05 → 0.06 이면 +0.2 (= +20%) */
    public static Double lift(Double baseline, Double variant) {
        if (baseline == null || variant == null || baseline == 0) return null;
        return (variant - baseline) / baseline;
    }

    /**
     * 두 비율 차이의 z 통계량 (합동 비율). |z| > 1.96 이면 대략 95% 수준에서 우연이라 보기 어렵다.
     * 학습용 근사: 노출 단위 독립을 가정한다 (실제로는 같은 유저의 노출끼리 상관이 있어 유저 단위 분석이 더 정확).
     */
    public static Double twoProportionZ(long x1, long n1, long x2, long n2) {
        if (n1 == 0 || n2 == 0) return null;
        double p1 = (double) x1 / n1, p2 = (double) x2 / n2;
        double p = (double) (x1 + x2) / (n1 + n2);
        double se = Math.sqrt(p * (1 - p) * (1.0 / n1 + 1.0 / n2));
        return se == 0 ? null : (p2 - p1) / se;
    }
}
